from __future__ import annotations

import hashlib
import io
import json
import sys
from pathlib import Path

import pytest
from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from fieldcapture_backend.config import REPO_DIR, Settings  # noqa: E402
from fieldcapture_backend.models import DamageLlm, LlmNumber, LlmText, NameplateLlm, NoteLlm  # noqa: E402


@pytest.fixture
def settings(tmp_path: Path) -> Settings:
    return Settings(data_dir=tmp_path / "data", api_token="t0k", extractor="claude", catalogue_path=REPO_DIR / "config" / "line_items.yaml")


@pytest.fixture
def auth() -> dict:
    return {"Authorization": "Bearer t0k"}


def jpeg(color=(120, 120, 120), size=(64, 48)) -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", size, color).save(buf, format="JPEG")
    return buf.getvalue()


def sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def text(value, confidence=0.9, status="extracted", evidence="seen"):
    return LlmText(value=value, confidence=confidence, evidence=evidence if value else None, status=status if value else "not_visible")


def num(value, confidence=0.6, evidence="outlet plate"):
    return LlmNumber(value=value, confidence=confidence, evidence=evidence, status="extracted" if value is not None else "not_visible")


def nameplate_out(**kw) -> NameplateLlm:
    base = dict(
        appliance_type=text("water heater"), manufacturer=text("A.O. Smith"), model_number=text("GCR-40 200"),
        serial_number=text("1824A012345"), manufacture_date=text(None), image_issues=[],
    )
    base.update(kw)
    return NameplateLlm(**base)


def damage_out(**kw) -> DamageLlm:
    base = dict(
        damage_present=True, damage_type=text("water_stain"), surface_material=text("drywall"), width_ft=num(3.0),
        height_ft=num(2.0), area_sqft=num(6.0), reference_object="outlet plate", severity=text("moderate"),
        description="Brown water stain about 3 by 2 feet above the outlet.", image_issues=[],
    )
    base.update(kw)
    return DamageLlm(**base)


def note_out(**kw) -> NoteLlm:
    base = dict(
        observation="Subfloor is soft next to the sink cabinet.", category="damage_observation", room=text(None),
        surface=text("subfloor"), damage_type=text("rot", 0.6), measurement=text(None),
    )
    base.update(kw)
    return NoteLlm(**base)


def job_body(job_id="job-1") -> dict:
    return {
        "job_id": job_id,
        "title": "Test walk",
        "created_at": 1_764_300_000_000,
        "device": {"glasses_model": "RAYBAN_META (mock)", "is_mock": True, "dat_sdk_version": "1.1.0", "phone_model": "Redmi 10"},
        "walkthroughs": [
            {
                "id": "walk-1",
                "started_at": 1_764_300_000_000,
                "ended_at": 1_764_300_600_000,
                "phase": "STOPPED",
                "events": [
                    {"at": 1_764_300_000_000, "type": "WALK_STARTED"},
                    {"at": 1_764_300_001_000, "type": "GLASSES_CONNECTED"},
                    {"at": 1_764_300_100_000, "type": "DEVICE_LOST", "detail": "DEVICE_LOST"},
                    {"at": 1_764_300_101_000, "type": "RECONNECT_ATTEMPT", "detail": "attempt 1"},
                    {"at": 1_764_300_105_000, "type": "RECONNECTED", "detail": "attempt 1"},
                    {"at": 1_764_300_200_000, "type": "PAUSED", "detail": "user"},
                    {"at": 1_764_300_260_000, "type": "RESUMED", "detail": "user"},
                    {"at": 1_764_300_600_000, "type": "WALK_STOPPED"},
                ],
            }
        ],
    }


def capture_meta(capture_id: str, kind: str, image: bytes | None = None, **kw) -> str:
    meta = {
        "id": capture_id, "job_id": kw.pop("job_id", "job-1"), "walkthrough_id": "walk-1", "type": kind,
        "captured_at": 1_764_300_050_000, "command_at": 1_764_300_049_800, "transcript": f"capture {kind.lower()}",
        "asr_confidence": 0.92, "room": "kitchen", "room_inferred": False, "surface": "north wall" if kind == "DAMAGE" else None,
        "note_text": "subfloor soft by the cabinet" if kind == "NOTE" else None,
        "image_sha256": sha(image) if image else None, "image_width": 720 if image else None, "image_height": 1280 if image else None,
        "image_source": "GLASSES_PHOTO" if image else None, "quality_verdict": "PASS" if image else None,
    }
    meta.update(kw)
    return json.dumps(meta)
