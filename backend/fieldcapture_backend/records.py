"""Job record assembly and validation. The record is rebuilt from the database on every request,
so it always reflects the latest uploads and extractions, and validated against the published
JSON schema before it leaves the server."""

from __future__ import annotations

import json
import statistics
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

import jsonschema

from .config import REPO_DIR
from .estimation import build_estimate
from .models import (
    CaptureRecord,
    DamageObservation,
    Disconnect,
    EvidenceRef,
    JobRecord,
    JournalEventIn,
    Metrics,
    NameplateObservation,
    NoteObservation,
    Pause,
    ProcessingInfo,
    QualityInfo,
    SessionInfo,
)

SCHEMA_PATH = REPO_DIR / "schema" / "job_record.schema.json"


def iso(ms: int | None) -> str | None:
    if ms is None:
        return None
    return datetime.fromtimestamp(ms / 1000, tz=timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def job_record_schema() -> dict[str, Any]:
    schema = JobRecord.model_json_schema()
    schema["$schema"] = "https://json-schema.org/draft/2020-12/schema"
    schema["$id"] = "https://fieldcapture.example/schema/job_record.schema.json"
    # Observation item schemas are listed for documentation and used for validation below.
    schema.setdefault("$defs", {})
    for model in (NameplateObservation, DamageObservation, NoteObservation):
        sub = model.model_json_schema()
        schema["$defs"].update(sub.pop("$defs", {}))
        schema["$defs"][model.__name__] = sub
    schema["properties"]["observations"] = {
        "type": "object",
        "properties": {
            "nameplates": {"type": "array", "items": {"$ref": "#/$defs/NameplateObservation"}},
            "damages": {"type": "array", "items": {"$ref": "#/$defs/DamageObservation"}},
            "notes": {"type": "array", "items": {"$ref": "#/$defs/NoteObservation"}},
        },
        "required": ["nameplates", "damages", "notes"],
        "additionalProperties": False,
    }
    return schema


def write_schema(path: Path = SCHEMA_PATH) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(job_record_schema(), indent=2) + "\n")
    return path


def validate_record(record: dict[str, Any]) -> None:
    jsonschema.validate(record, job_record_schema())


def _sessions(walkthroughs: list[dict]) -> list[SessionInfo]:
    out = []
    for w in walkthroughs:
        events = [JournalEventIn(**e) for e in w.get("events", [])]
        pauses: list[Pause] = []
        disconnects: list[Disconnect] = []
        for e in events:
            if e.type == "PAUSED":
                pauses.append(Pause(at=iso(e.at), resumed_at=None, by=e.detail))  # type: ignore[arg-type]
            elif e.type == "RESUMED" and pauses and pauses[-1].resumed_at is None:
                pauses[-1].resumed_at = iso(e.at)
            elif e.type in ("DEVICE_LOST", "SUSPENDED"):
                disconnects.append(Disconnect(lost_at=iso(e.at), reason=e.detail, restored_at=None))  # type: ignore[arg-type]
            elif e.type == "RECONNECT_ATTEMPT" and disconnects and disconnects[-1].restored_at is None:
                disconnects[-1].reconnect_attempts += 1
            elif e.type in ("RECONNECTED", "GLASSES_CONNECTED") and disconnects and disconnects[-1].restored_at is None:
                disconnects[-1].restored_at = iso(e.at)
        out.append(
            SessionInfo(
                session_id=w["id"], started_at=iso(w["started_at"]), ended_at=iso(w.get("ended_at")),  # type: ignore[arg-type]
                phase=w.get("phase", "UNKNOWN"), pauses=pauses, disconnects=disconnects, journal=events,
            )
        )
    return out


def build_record(job: dict[str, Any], captures: list[dict[str, Any]], catalogue_path: Path) -> dict[str, Any]:
    capture_records: list[CaptureRecord] = []
    observations: dict[str, list[dict]] = {"nameplates": [], "damages": [], "notes": []}
    to_record_ms: list[float] = []
    receive_lag_ms: list[float] = []
    latencies: list[int] = []
    cost = 0.0
    tokens_in = tokens_out = 0

    for c in captures:
        m = c["meta"]
        status = c["status"]
        processing = ProcessingInfo(
            status=status, model=c.get("model"), latency_ms=c.get("latency_ms"), input_tokens=c.get("input_tokens"),
            output_tokens=c.get("output_tokens"), cost_usd=c.get("cost_usd"), error=c.get("error"),
        )
        evidence = (
            EvidenceRef(uri=f"evidence/{c['job_id']}/{c['capture_id']}.jpg", sha256=c["image_sha256"], width=m.get("image_width"),
                        height=m.get("image_height"), source=m.get("image_source"))
            if c.get("image_sha256") else None
        )
        quality = (
            QualityInfo(
                verdict=m.get("quality_verdict"), reasons=[r for r in (m.get("quality_reasons") or "").split(",") if r],
                sharpness=m.get("blur_score"), mean_luma=m.get("mean_luma"), dark_fraction=m.get("dark_fraction"),
                glare_fraction=m.get("glare_fraction"), attempts=m.get("capture_attempts", 1), retake_count=m.get("retake_count", 0),
            )
            if m["type"] != "NOTE" else None
        )
        capture_records.append(
            CaptureRecord(
                capture_id=c["capture_id"], walkthrough_id=m["walkthrough_id"], type=m["type"], captured_at=iso(m["captured_at"]),  # type: ignore[arg-type]
                transcript=m.get("transcript"), asr_confidence=m.get("asr_confidence"), evidence=evidence, quality=quality,
                superseded_by=m.get("superseded_by"), processing=processing,
            )
        )
        receive_lag_ms.append(c["received_at"] - m["captured_at"])
        if c.get("cost_usd"):
            cost += c["cost_usd"]
            tokens_in += c.get("input_tokens") or 0
            tokens_out += c.get("output_tokens") or 0
        if status == "done":
            if c.get("latency_ms"):
                latencies.append(c["latency_ms"])
            if c.get("finished_at"):
                to_record_ms.append(c["finished_at"] - m["captured_at"])
        # Superseded captures stay as evidence but don't produce observations or line items.
        if status != "done" or not c.get("fields") or m.get("superseded_by"):
            continue
        body = {"observation_id": f"obs-{c['capture_id'][:8]}", "capture_id": c["capture_id"], **c["fields"]}
        key = {"NAMEPLATE": "nameplates", "DAMAGE": "damages", "NOTE": "notes"}[m["type"]]
        model = {"nameplates": NameplateObservation, "damages": DamageObservation, "notes": NoteObservation}[key]
        observations[key].append(model.model_validate(body).model_dump(mode="json"))

    estimate = build_estimate(observations, catalogue_path)
    statuses = {c["status"] for c in captures}
    if not job.get("finalized_at"):
        processing_status = "capturing"
    elif statuses & {"pending", "processing"}:
        processing_status = "extracting"
    elif "failed" in statuses:
        processing_status = "partial" if "done" in statuses else "failed"
    else:
        processing_status = "complete"

    sessions = _sessions(job["walkthroughs"])
    photos = [c for c in captures if c["meta"]["type"] != "NOTE"]
    record = JobRecord(
        job_id=job["job_id"],
        session_id=sessions[-1].session_id if sessions else (captures[0]["meta"]["walkthrough_id"] if captures else "none"),
        title=job["title"],
        created_at=iso(job["created_at"]),  # type: ignore[arg-type]
        completed_at=iso(job.get("finalized_at")),
        generated_at=iso(int(datetime.now(timezone.utc).timestamp() * 1000)),  # type: ignore[arg-type]
        processing_status=processing_status,  # type: ignore[arg-type]
        device=job["device"],
        sessions=sessions,
        captures=capture_records,
        observations=observations,  # type: ignore[arg-type]
        estimate=estimate,
        metrics=Metrics(
            captures=len(captures),
            photos=len(photos),
            notes=len(captures) - len(photos),
            retake_suggested=sum(1 for c in photos if c["meta"].get("quality_verdict") == "RETAKE_SUGGESTED"),
            extraction_cost_usd=round(cost, 5),
            input_tokens=tokens_in,
            output_tokens=tokens_out,
            avg_extraction_latency_ms=round(statistics.mean(latencies), 1) if latencies else None,
            capture_to_record_ms_p50=statistics.median(to_record_ms) if to_record_ms else None,
            upload_received_lag_ms_p50=statistics.median(receive_lag_ms) if receive_lag_ms else None,
        ),
    ).model_dump(mode="json")
    validate_record(record)
    return record
