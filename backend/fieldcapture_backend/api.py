"""HTTP API the phone syncs to.

Idempotency is the core contract: the phone retries every upload until it gets a 2xx, so
`PUT /v1/captures/{id}` with the same id and bytes is a no-op (200 "duplicate"), and with different
bytes is a 409 (never silently overwrite evidence).
"""

from __future__ import annotations

import hashlib
import logging
import os
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import Depends, FastAPI, File, Form, Header, HTTPException, UploadFile
from fastapi.responses import FileResponse, JSONResponse
from pydantic import ValidationError

from .config import Settings, settings as load_settings
from .db import Database
from .llm import Extractor, make_extractor
from .models import CaptureMeta, JobUpsert
from .records import build_record
from .worker import ExtractionWorker

log = logging.getLogger("fieldcapture.api")


def create_app(cfg: Settings | None = None, extractor: Extractor | None = None, start_worker: bool = True) -> FastAPI:
    cfg = cfg or load_settings()
    db = Database(cfg.db_path)
    extractor = extractor or make_extractor(cfg.extractor, cfg.model, cfg.effort, cfg.fallbacks, cfg.max_image_side)
    worker = ExtractionWorker(db, extractor, cfg.evidence_dir)

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        if start_worker:
            worker.start()
        log.info("FieldCapture back office: extractor=%s model=%s data=%s", cfg.extractor, extractor.model, cfg.data_dir)
        yield
        worker.stop()

    app = FastAPI(title="FieldCapture back office", version="1.0", lifespan=lifespan)
    app.state.db = db
    app.state.worker = worker
    app.state.settings = cfg

    def auth(authorization: str | None = Header(default=None)) -> None:
        if authorization != f"Bearer {cfg.api_token}":
            raise HTTPException(401, "missing or wrong bearer token")

    @app.get("/healthz")
    def healthz() -> dict:
        return {"ok": True, "extractor": cfg.extractor, "model": extractor.model}

    @app.put("/v1/jobs/{job_id}", dependencies=[Depends(auth)])
    def upsert_job(job_id: str, body: JobUpsert) -> dict:
        if body.job_id != job_id:
            raise HTTPException(400, "job_id in path and body differ")
        db.upsert_job(job_id, body.title, body.created_at, body.device.model_dump(), [w.model_dump() for w in body.walkthroughs])
        return {"status": "ok"}

    @app.put("/v1/captures/{capture_id}", dependencies=[Depends(auth)])
    async def put_capture(capture_id: str, metadata: str = Form(...), image: UploadFile | None = File(default=None)) -> JSONResponse:
        try:
            meta = CaptureMeta.model_validate_json(metadata)
        except ValidationError as e:
            raise HTTPException(422, f"bad metadata: {e.errors()[:3]}") from e
        if meta.id != capture_id:
            raise HTTPException(400, "capture id in path and metadata differ")
        if db.job(meta.job_id) is None:
            # Order matters: the phone uploads the job first. 409 tells it to retry later.
            raise HTTPException(409, "unknown job; upload the job first")

        data = await image.read() if image is not None else None
        sha = hashlib.sha256(data).hexdigest() if data is not None else None
        if data is not None and meta.image_sha256 and sha != meta.image_sha256:
            raise HTTPException(422, "image bytes don't match image_sha256 (corrupted in transit)")

        existing = db.capture(capture_id)
        if existing is not None:
            if sha is not None and existing["image_sha256"] not in (None, sha):
                raise HTTPException(409, "capture id already stored with different image bytes")
            db.update_capture_meta(capture_id, meta.model_dump())
            return JSONResponse({"status": "duplicate"}, status_code=200)

        if meta.type != "NOTE" and data is None:
            raise HTTPException(422, "photo capture without image")
        path: str | None = None
        if data is not None:
            target = cfg.evidence_dir / meta.job_id / f"{capture_id}.jpg"
            target.parent.mkdir(parents=True, exist_ok=True)
            tmp = target.with_suffix(".tmp")
            tmp.write_bytes(data)
            os.replace(tmp, target)
            path = str(target)
        # Superseded photos are kept as evidence but not sent to the model (cost).
        db.insert_capture(capture_id, meta.job_id, meta.model_dump(), path, sha, needs_extraction=meta.superseded_by is None)
        return JSONResponse({"status": "stored"}, status_code=201)

    @app.post("/v1/jobs/{job_id}/finalize", dependencies=[Depends(auth)])
    def finalize(job_id: str) -> dict:
        if not db.finalize_job(job_id):
            raise HTTPException(404, "unknown job")
        return {"status": "finalized"}

    @app.get("/v1/jobs", dependencies=[Depends(auth)])
    def list_jobs() -> list[dict]:
        return db.jobs()

    @app.get("/v1/jobs/{job_id}/record", dependencies=[Depends(auth)])
    def record(job_id: str) -> dict:
        job = db.job(job_id)
        if job is None:
            raise HTTPException(404, "unknown job")
        return build_record(job, db.captures_for_job(job_id), cfg.catalogue_path)

    @app.get("/v1/jobs/{job_id}/status", dependencies=[Depends(auth)])
    def status(job_id: str) -> dict:
        if db.job(job_id) is None:
            raise HTTPException(404, "unknown job")
        caps = db.captures_for_job(job_id)
        counts: dict[str, int] = {}
        for c in caps:
            counts[c["status"]] = counts.get(c["status"], 0) + 1
        return {"job_id": job_id, "captures": len(caps), "extraction": counts}

    @app.get("/v1/evidence/{job_id}/{capture_id}.jpg", dependencies=[Depends(auth)])
    def evidence(job_id: str, capture_id: str) -> FileResponse:
        path = Path(cfg.evidence_dir / job_id / f"{capture_id}.jpg")
        if not path.exists():
            raise HTTPException(404)
        return FileResponse(path, media_type="image/jpeg")

    @app.get("/v1/metrics", dependencies=[Depends(auth)])
    def metrics() -> dict:
        return db.metrics()

    return app


def main() -> None:
    import uvicorn

    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(name)s %(message)s")
    host = os.environ.get("FIELDCAPTURE_HOST", "0.0.0.0")
    port = int(os.environ.get("FIELDCAPTURE_PORT", "8000"))
    uvicorn.run(create_app(), host=host, port=port)


if __name__ == "__main__":
    main()
