"""Model calls. One function per call shape, returning parsed + validated output with usage.

Every response is validated against the Pydantic model before anything downstream sees it;
a response that doesn't validate is a failed extraction, never silently "fixed".
"""

from __future__ import annotations

import base64
import copy
import io
import time
from dataclasses import dataclass
from typing import Protocol, TypeVar

import anthropic
from PIL import Image
from pydantic import BaseModel, ValidationError

from . import prompts
from .models import DamageLlm, LlmNumber, LlmText, NameplateLlm, NoteLlm
from .pricing import cost_usd

T = TypeVar("T", bound=BaseModel)

FALLBACK_BETA = "server-side-fallback-2026-07-01"


@dataclass
class LlmResult:
    parsed: BaseModel | None
    raw_text: str | None
    model: str
    input_tokens: int
    output_tokens: int
    latency_ms: int
    cost_usd: float
    error: str | None = None
    image_bytes_sent: int = 0
    image_size_sent: tuple[int, int] | None = None


class Extractor(Protocol):
    model: str

    def run(self, output_model: type[T], user_text: str, image_jpeg: bytes | None = None) -> LlmResult: ...


# --------------------------------------------------------------------------------------------
# Schema handling
# --------------------------------------------------------------------------------------------

# JSON Schema keywords structured outputs doesn't need (or may reject); validation of ranges is
# done by Pydantic after the call instead.
_DROP_KEYS = {"minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "multipleOf", "minLength", "maxLength", "default", "title"}


def strict_schema(model: type[BaseModel]) -> dict:
    """Pydantic JSON schema -> self-contained strict schema: refs inlined, every object closed
    (additionalProperties false) with all properties required (optional = nullable)."""
    schema = model.model_json_schema()
    defs = schema.pop("$defs", {})

    def resolve(node):
        if isinstance(node, dict):
            if "$ref" in node:
                name = node["$ref"].split("/")[-1]
                return resolve(copy.deepcopy(defs[name]))
            out = {k: resolve(v) for k, v in node.items() if k not in _DROP_KEYS}
            if out.get("type") == "object" and "properties" in out:
                out["additionalProperties"] = False
                out["required"] = list(out["properties"].keys())
            return out
        if isinstance(node, list):
            return [resolve(x) for x in node]
        return node

    return resolve(schema)


def prepare_image(jpeg: bytes, max_side: int | None) -> tuple[bytes, tuple[int, int]]:
    """Optionally downscale before sending. Image tokens ~ width*height/750, so halving the long
    side cuts image input cost ~4x; the eval measures what that does to accuracy."""
    with Image.open(io.BytesIO(jpeg)) as img:
        size = img.size
        if not max_side or max(size) <= max_side:
            return jpeg, size
        img = img.convert("RGB")
        img.thumbnail((max_side, max_side), Image.LANCZOS)
        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=90)
        return buf.getvalue(), img.size


# --------------------------------------------------------------------------------------------
# Claude
# --------------------------------------------------------------------------------------------


class ClaudeExtractor:
    def __init__(self, model: str = "claude-opus-5-5", effort: str = "low", fallbacks: bool = True, max_image_side: int | None = None):
        self.model = model
        self.effort = effort
        self.fallbacks = fallbacks and model in ("claude-opus-5-5", "claude-sonnet-5-5")
        self.max_image_side = max_image_side
        # Retries 408/409/429/5xx and connection errors with backoff.
        self.client = anthropic.Anthropic(max_retries=3, timeout=120)

    def run(self, output_model: type[T], user_text: str, image_jpeg: bytes | None = None) -> LlmResult:
        content: list[dict] = []
        sent_bytes, sent_size = 0, None
        if image_jpeg is not None:
            data, sent_size = prepare_image(image_jpeg, self.max_image_side)
            sent_bytes = len(data)
            content.append(
                {"type": "image", "source": {"type": "base64", "media_type": "image/jpeg", "data": base64.standard_b64encode(data).decode()}}
            )
        content.append({"type": "text", "text": user_text})
        request = dict(
            model=self.model,
            max_tokens=8000,
            system=prompts.SYSTEM,
            messages=[{"role": "user", "content": content}],
            output_config={"format": {"type": "json_schema", "schema": strict_schema(output_model)}, "effort": self.effort},
        )
        started = time.monotonic()
        try:
            if self.fallbacks:
                response = self.client.beta.messages.create(**request, betas=[FALLBACK_BETA], fallbacks="default")
            else:
                response = self.client.messages.create(**request)
        except anthropic.APIConnectionError as e:
            return self._failed(f"connection: {e}", started)
        except anthropic.RateLimitError as e:
            return self._failed(f"rate_limited: {e}", started)
        except anthropic.APIStatusError as e:
            return self._failed(f"api_{e.status_code}: {e.message}", started)
        latency = int((time.monotonic() - started) * 1000)
        usage = response.usage
        result = LlmResult(
            parsed=None,
            raw_text=None,
            model=self.model,
            input_tokens=usage.input_tokens,
            output_tokens=usage.output_tokens,
            latency_ms=latency,
            cost_usd=cost_usd(self.model, usage.input_tokens, usage.output_tokens),
            image_bytes_sent=sent_bytes,
            image_size_sent=sent_size,
        )
        if response.stop_reason == "refusal":
            result.error = "refused"
            return result
        if response.stop_reason == "max_tokens":
            result.error = "truncated (max_tokens)"
            return result
        text = next((b.text for b in response.content if b.type == "text"), None)
        result.raw_text = text
        if text is None:
            result.error = "no text block"
            return result
        try:
            result.parsed = output_model.model_validate_json(text)
        except ValidationError as e:
            result.error = f"invalid_output: {e.errors()[:3]}"
        return result

    def _failed(self, error: str, started: float) -> LlmResult:
        return LlmResult(None, None, self.model, 0, 0, int((time.monotonic() - started) * 1000), 0.0, error=error)


# --------------------------------------------------------------------------------------------
# Offline extractor: no key, no network. Deliberately does NOT pretend to read images: image
# fields come back not_visible with zero confidence, so a record built with it can never be
# mistaken for real extraction. Notes get a transparent keyword pass.
# --------------------------------------------------------------------------------------------

_NOTE_DAMAGE_KEYWORDS = {
    "mold": "mold_suspected",
    "mould": "mold_suspected",
    "stain": "water_stain",
    "leak": "active_leak",
    "drip": "active_leak",
    "soft": "rot",
    "rot": "rot",
    "swell": "swelling",
    "bubbl": "peeling_paint",
    "peel": "peeling_paint",
    "crack": "crack",
    "sag": "ceiling_sag",
}
_SURFACES = ["subfloor", "floor", "ceiling", "wall", "baseboard", "cabinet", "window", "door", "insulation", "drywall"]


def _nothing() -> LlmText:
    return LlmText(value=None, confidence=0.0, evidence=None, status="not_visible")


class OfflineExtractor:
    model = "fake"

    def run(self, output_model: type[T], user_text: str, image_jpeg: bytes | None = None) -> LlmResult:
        if output_model is NameplateLlm:
            parsed: BaseModel = NameplateLlm(
                appliance_type=_nothing(), manufacturer=_nothing(), model_number=_nothing(), serial_number=_nothing(),
                manufacture_date=_nothing(), image_issues=["offline extractor: image not read"],
            )
        elif output_model is DamageLlm:
            nothing_num = LlmNumber(value=None, confidence=0.0, evidence=None, status="not_visible")
            parsed = DamageLlm(
                damage_present=True, damage_type=_nothing(), surface_material=_nothing(), width_ft=nothing_num,
                height_ft=nothing_num, area_sqft=nothing_num, reference_object=None, severity=_nothing(),
                description="Not analysed (offline extractor).", image_issues=["offline extractor: image not read"],
            )
        else:
            text = user_text.split('Voice note: "', 1)[-1].rstrip('"').lower()
            dmg = next((v for k, v in _NOTE_DAMAGE_KEYWORDS.items() if k in text), None)
            surface = next((s for s in _SURFACES if s in text), None)
            parsed = NoteLlm(
                observation=text,
                category="damage_observation" if dmg else "other",
                room=_nothing(),
                surface=LlmText(value=surface, confidence=0.5, evidence=surface, status="extracted") if surface else _nothing(),
                damage_type=LlmText(value=dmg, confidence=0.4, evidence=dmg, status="extracted") if dmg else _nothing(),
                measurement=_nothing(),
            )
        return LlmResult(parsed, parsed.model_dump_json(), "fake", 0, 0, 0, 0.0)


class ScriptedExtractor:
    """Tests: returns queued outputs (or errors) in order."""

    def __init__(self, outputs: list[BaseModel | str], model: str = "claude-opus-5-5"):
        self.outputs = list(outputs)
        self.model = model
        self.calls: list[tuple[type, str, bool]] = []

    def run(self, output_model: type[T], user_text: str, image_jpeg: bytes | None = None) -> LlmResult:
        self.calls.append((output_model, user_text, image_jpeg is not None))
        item = self.outputs.pop(0)
        if isinstance(item, str):
            return LlmResult(None, None, self.model, 1000, 100, 1500, cost_usd(self.model, 1000, 100), error=item)
        return LlmResult(item, item.model_dump_json(), self.model, 1500, 300, 2000, cost_usd(self.model, 1500, 300))


def make_extractor(name: str, model: str, effort: str, fallbacks: bool, max_image_side: int | None) -> Extractor:
    if name == "fake":
        return OfflineExtractor()
    return ClaudeExtractor(model=model, effort=effort, fallbacks=fallbacks, max_image_side=max_image_side)
