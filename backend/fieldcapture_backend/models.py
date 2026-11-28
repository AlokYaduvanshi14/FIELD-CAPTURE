"""Data contracts.

Three groups:
1. What the model must return (strict JSON schemas sent as structured outputs).
2. What the phone uploads.
3. The job record: the deliverable. `schema/job_record.schema.json` is generated from JobRecord.
"""

from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field

# --------------------------------------------------------------------------------------------
# 1. Model outputs. Every extracted value carries the model's own confidence and the verbatim
#    evidence it read, and may say "illegible" / "not_visible" instead of guessing.
# --------------------------------------------------------------------------------------------

ReadStatus = Literal["extracted", "illegible", "not_visible"]


class Strict(BaseModel):
    model_config = ConfigDict(extra="forbid")


class LlmText(Strict):
    value: str | None = Field(description="Exactly as printed/seen. null if not readable.")
    confidence: float = Field(ge=0, le=1, description="Probability the value is exactly right.")
    evidence: str | None = Field(description="Verbatim characters/visual cue the value came from.")
    status: ReadStatus


class LlmNumber(Strict):
    value: float | None
    confidence: float = Field(ge=0, le=1)
    evidence: str | None = Field(description="How it was estimated, e.g. reference object used.")
    status: ReadStatus


class NameplateLlm(Strict):
    appliance_type: LlmText
    manufacturer: LlmText
    model_number: LlmText
    serial_number: LlmText
    manufacture_date: LlmText = Field(description="As printed; normalise to YYYY-MM or YYYY if possible.")
    image_issues: list[str] = Field(description="e.g. glare, cut_off, blurry, angled, dark. Empty if none.")


DAMAGE_TYPES = [
    "water_stain",
    "active_leak",
    "mold_suspected",
    "drywall_damage",
    "swelling",
    "peeling_paint",
    "crack",
    "ceiling_sag",
    "rot",
    "other",
    "none",
]
MATERIALS = ["drywall", "plaster", "wood", "tile", "carpet", "laminate", "vinyl", "concrete", "insulation", "other", "unknown"]


class DamageLlm(Strict):
    damage_present: bool
    damage_type: LlmText = Field(description=f"One of: {', '.join(DAMAGE_TYPES)}")
    surface_material: LlmText = Field(description=f"One of: {', '.join(MATERIALS)}")
    width_ft: LlmNumber = Field(description="Approximate width of the affected area in feet.")
    height_ft: LlmNumber = Field(description="Approximate height of the affected area in feet.")
    area_sqft: LlmNumber = Field(description="Approximate affected area in square feet.")
    reference_object: str | None = Field(description="Object of known size used for scale (outlet plate, door, tile, baseboard...).")
    severity: LlmText = Field(description="minor | moderate | severe")
    description: str = Field(description="One sentence a back-office estimator can use.")
    image_issues: list[str]


NOTE_CATEGORIES = ["damage_observation", "measurement", "cause", "homeowner_statement", "safety", "access", "other"]


class NoteLlm(Strict):
    observation: str = Field(description="The note restated as a clear, specific observation.")
    category: Literal["damage_observation", "measurement", "cause", "homeowner_statement", "safety", "access", "other"]
    room: LlmText
    surface: LlmText
    damage_type: LlmText = Field(description=f"One of: {', '.join(DAMAGE_TYPES)}, or null if none is identifiable.")
    measurement: LlmText = Field(description="Any number with unit mentioned (e.g. '30% moisture'), else null.")


# --------------------------------------------------------------------------------------------
# 2. Uploads from the phone.
# --------------------------------------------------------------------------------------------


class DeviceInfo(BaseModel):
    glasses_model: str | None = None
    is_mock: bool = True
    dat_sdk_version: str | None = None
    phone_model: str | None = None
    os_version: str | None = None
    app_version: str | None = None


class JournalEventIn(BaseModel):
    at: int
    type: str
    detail: str | None = None


class WalkthroughIn(BaseModel):
    id: str
    started_at: int
    ended_at: int | None = None
    phase: str
    events: list[JournalEventIn] = []


class JobUpsert(BaseModel):
    job_id: str
    title: str
    created_at: int
    device: DeviceInfo = DeviceInfo()
    walkthroughs: list[WalkthroughIn] = []


class CaptureMeta(BaseModel):
    """Mirror of the phone's `captures` row. Timestamps are epoch milliseconds (phone clock)."""

    id: str
    job_id: str
    walkthrough_id: str
    type: Literal["NAMEPLATE", "DAMAGE", "NOTE"]
    captured_at: int
    command_at: int | None = None
    transcript: str | None = None
    asr_confidence: float | None = None
    room: str | None = None
    room_inferred: bool = False
    surface: str | None = None
    note_text: str | None = None
    image_sha256: str | None = None
    image_width: int | None = None
    image_height: int | None = None
    image_source: str | None = None
    blur_score: float | None = None
    mean_luma: float | None = None
    dark_fraction: float | None = None
    glare_fraction: float | None = None
    quality_verdict: str | None = None
    quality_reasons: str | None = None
    retake_count: int = 0
    capture_attempts: int = 1
    superseded_by: str | None = None


# --------------------------------------------------------------------------------------------
# 3. Job record.
# --------------------------------------------------------------------------------------------

FieldStatus = Literal["extracted", "illegible", "not_visible", "inferred", "from_voice", "derived"]
FieldSource = Literal["vision_llm", "text_llm", "voice_command", "serial_decode", "rule", "context"]


class ExtractedField(BaseModel):
    value: Any = Field(description="The value, or null when not determinable.")
    confidence: float = Field(ge=0, le=1, description="Calibrated confidence after validation rules.")
    model_confidence: float | None = Field(default=None, ge=0, le=1, description="Raw confidence reported by the model.")
    status: FieldStatus
    source: FieldSource
    evidence: str | None = None
    flags: list[str] = Field(default_factory=list, description="Validation findings that lowered confidence.")


class EvidenceRef(BaseModel):
    uri: str = Field(description="Server-relative path of the stored JPEG.")
    sha256: str
    width: int | None = None
    height: int | None = None
    source: str | None = Field(default=None, description="GLASSES_PHOTO (Stream.capturePhoto) or PHONE_FALLBACK.")


class QualityInfo(BaseModel):
    verdict: str | None
    reasons: list[str] = []
    sharpness: float | None = None
    mean_luma: float | None = None
    dark_fraction: float | None = None
    glare_fraction: float | None = None
    attempts: int = 1
    retake_count: int = 0


class ProcessingInfo(BaseModel):
    status: Literal["pending", "processing", "done", "failed", "skipped"]
    model: str | None = None
    latency_ms: int | None = None
    input_tokens: int | None = None
    output_tokens: int | None = None
    cost_usd: float | None = None
    error: str | None = None


class CaptureRecord(BaseModel):
    capture_id: str
    walkthrough_id: str
    type: Literal["NAMEPLATE", "DAMAGE", "NOTE"]
    captured_at: str
    transcript: str | None
    asr_confidence: float | None
    evidence: EvidenceRef | None
    quality: QualityInfo | None
    superseded_by: str | None
    processing: ProcessingInfo


class NameplateObservation(BaseModel):
    observation_id: str
    capture_id: str
    room: ExtractedField
    appliance_type: ExtractedField
    manufacturer: ExtractedField
    model_number: ExtractedField
    serial_number: ExtractedField
    manufacture_date: ExtractedField
    image_issues: list[str] = []


class DamageObservation(BaseModel):
    observation_id: str
    capture_id: str
    room: ExtractedField
    surface: ExtractedField
    damage_type: ExtractedField
    surface_material: ExtractedField
    width_ft: ExtractedField
    height_ft: ExtractedField
    area_sqft: ExtractedField
    severity: ExtractedField
    description: str
    size_method: Literal["visual_reference_estimate"] = "visual_reference_estimate"
    reference_object: str | None
    image_issues: list[str] = []


class NoteObservation(BaseModel):
    observation_id: str
    capture_id: str
    original_text: str
    observation: ExtractedField
    category: ExtractedField
    room: ExtractedField
    surface: ExtractedField
    damage_type: ExtractedField
    measurement: ExtractedField


class LineItem(BaseModel):
    code: str
    description: str
    unit: str
    quantity: float
    quantity_basis: Literal["visual_estimate", "allowance", "count"] = Field(
        description="How the quantity was obtained. Never 'measured': no tape measure was involved."
    )
    approximate: Literal[True] = True
    confidence: float = Field(ge=0, le=1)
    source_observation_ids: list[str]
    rationale: str


class Estimate(BaseModel):
    catalogue_version: str
    line_items: list[LineItem]
    disclaimer: str


class Pause(BaseModel):
    at: str
    resumed_at: str | None
    by: str | None


class Disconnect(BaseModel):
    lost_at: str
    reason: str | None
    restored_at: str | None
    reconnect_attempts: int = 0


class SessionInfo(BaseModel):
    session_id: str
    started_at: str
    ended_at: str | None
    phase: str
    pauses: list[Pause]
    disconnects: list[Disconnect]
    journal: list[JournalEventIn]


class Metrics(BaseModel):
    captures: int
    photos: int
    notes: int
    retake_suggested: int
    extraction_cost_usd: float
    input_tokens: int
    output_tokens: int
    avg_extraction_latency_ms: float | None
    capture_to_record_ms_p50: float | None = Field(description="Phone capture time to extraction finished, median.")
    upload_received_lag_ms_p50: float | None = Field(description="Phone capture time to server receipt, median (includes offline time).")


class JobRecord(BaseModel):
    schema_version: Literal["1.0"] = "1.0"
    job_id: str
    session_id: str = Field(description="The (latest) walk-through session of this job.")
    title: str
    created_at: str
    completed_at: str | None
    generated_at: str
    processing_status: Literal["capturing", "extracting", "complete", "partial", "failed"]
    device: DeviceInfo
    sessions: list[SessionInfo]
    captures: list[CaptureRecord]
    observations: dict[Literal["nameplates", "damages", "notes"], list[Any]] = Field(
        description="nameplates: NameplateObservation[], damages: DamageObservation[], notes: NoteObservation[]"
    )
    estimate: Estimate
    metrics: Metrics
