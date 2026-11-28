"""Capture -> observation: model call + validation rules. Shared by the server and the eval, so the
eval measures exactly what runs in production."""

from __future__ import annotations

from dataclasses import dataclass
from datetime import date
from typing import Any

from . import prompts
from .llm import Extractor, LlmResult
from .models import (
    DAMAGE_TYPES,
    MATERIALS,
    DamageLlm,
    ExtractedField,
    NameplateLlm,
    NoteLlm,
)
from .validators import (
    apply_image_issues,
    check_dimensions,
    check_identifier,
    check_manufacture_date,
    check_model_serial_swap,
    normalise_brand,
    number_field,
    penalise,
    text_field,
    voice_field,
)


@dataclass
class Extraction:
    fields: dict[str, Any] | None  # observation body (without ids), JSON-ready
    llm: LlmResult


def _dump(fields: dict[str, Any]) -> dict[str, Any]:
    return {k: (v.model_dump() if isinstance(v, ExtractedField) else v) for k, v in fields.items()}


def extract_nameplate(extractor: Extractor, image: bytes, room: str | None = None, room_inferred: bool = False,
                      asr_confidence: float | None = None, today: date | None = None) -> Extraction:
    result = extractor.run(NameplateLlm, prompts.NAMEPLATE, image)
    if result.parsed is None:
        return Extraction(None, result)
    out: NameplateLlm = result.parsed  # type: ignore[assignment]
    manufacturer = text_field(out.manufacturer)
    model = text_field(out.model_number)
    serial = text_field(out.serial_number)
    appliance = text_field(out.appliance_type)
    mfg = text_field(out.manufacture_date)
    normalise_brand(manufacturer)
    check_identifier(model, "model")
    check_identifier(serial, "serial")
    check_model_serial_swap(model, serial)
    apply_image_issues([manufacturer, model, serial, appliance, mfg], out.image_issues)
    mfg = check_manufacture_date(mfg, manufacturer, serial, today)
    fields = {
        "room": voice_field(room, asr_confidence, room_inferred),
        "appliance_type": appliance,
        "manufacturer": manufacturer,
        "model_number": model,
        "serial_number": serial,
        "manufacture_date": mfg,
        "image_issues": out.image_issues,
    }
    return Extraction(_dump(fields), result)


def extract_damage(extractor: Extractor, image: bytes, room: str | None, surface: str | None, room_inferred: bool = False,
                   asr_confidence: float | None = None) -> Extraction:
    result = extractor.run(DamageLlm, prompts.damage(room, surface), image)
    if result.parsed is None:
        return Extraction(None, result)
    out: DamageLlm = result.parsed  # type: ignore[assignment]
    damage_type = text_field(out.damage_type)
    if damage_type.value is not None and damage_type.value not in DAMAGE_TYPES:
        penalise(damage_type, 0.7, f"'{damage_type.value}' not in damage vocabulary; mapped to other")
        damage_type.value = "other"
    if not out.damage_present and damage_type.value not in (None, "none"):
        penalise(damage_type, 0.5, "model says no damage present but named a damage type")
    material = text_field(out.surface_material)
    if material.value is not None and material.value not in MATERIALS:
        material.value = "other"
    width, height, area = number_field(out.width_ft), number_field(out.height_ft), number_field(out.area_sqft)
    area = check_dimensions(width, height, area, out.reference_object)
    severity = text_field(out.severity)
    apply_image_issues([damage_type, material, width, height, area, severity], out.image_issues)
    fields = {
        "room": voice_field(room, asr_confidence, room_inferred),
        "surface": voice_field(surface, asr_confidence, False),
        "damage_type": damage_type,
        "surface_material": material,
        "width_ft": width,
        "height_ft": height,
        "area_sqft": area,
        "severity": severity,
        "description": out.description,
        "size_method": "visual_reference_estimate",
        "reference_object": out.reference_object,
        "image_issues": out.image_issues,
    }
    return Extraction(_dump(fields), result)


def extract_note(extractor: Extractor, text: str, room: str | None, room_inferred: bool = False,
                 asr_confidence: float | None = None) -> Extraction:
    result = extractor.run(NoteLlm, prompts.note(text, room))
    if result.parsed is None:
        return Extraction(None, result)
    out: NoteLlm = result.parsed  # type: ignore[assignment]
    asr = asr_confidence if asr_confidence and asr_confidence > 0 else 0.9
    source = "text_llm" if extractor.model != "fake" else "rule"
    note_room = text_field(out.room, source)
    if note_room.value is None and room is not None:
        note_room = voice_field(room, asr_confidence, True)
    damage_type = text_field(out.damage_type, source)
    if damage_type.value is not None and damage_type.value not in DAMAGE_TYPES:
        damage_type.value = "other"
    fields = {
        "original_text": text,
        "observation": ExtractedField(value=out.observation, confidence=round(min(asr, 0.95), 3), status="extracted", source=source,
                                      evidence=text, flags=[] if asr_confidence else ["no recognizer confidence; assumed 0.9"]),
        "category": ExtractedField(value=out.category, confidence=0.8 if source == "text_llm" else 0.3, status="extracted", source=source),
        "room": note_room,
        "surface": text_field(out.surface, source),
        "damage_type": damage_type,
        "measurement": text_field(out.measurement, source),
    }
    return Extraction(_dump(fields), result)
