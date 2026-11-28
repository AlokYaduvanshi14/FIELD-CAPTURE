from __future__ import annotations

from fastapi.testclient import TestClient

from conftest import capture_meta, damage_out, jpeg, job_body, nameplate_out, note_out
from fieldcapture_backend.api import create_app
from fieldcapture_backend.llm import ScriptedExtractor
from fieldcapture_backend.records import validate_record


def make(settings, outputs):
    extractor = ScriptedExtractor(outputs)
    app = create_app(settings, extractor=extractor, start_worker=False)
    return TestClient(app), app, extractor


def put_capture(client, auth, capture_id, kind, image=None, **kw):
    files = {"image": ("x.jpg", image, "image/jpeg")} if image is not None else None
    return client.put(f"/v1/captures/{capture_id}", headers=auth, data={"metadata": capture_meta(capture_id, kind, image, **kw)}, files=files)


def test_requires_token(settings):
    client, _, _ = make(settings, [])
    assert client.put("/v1/jobs/job-1", json=job_body()).status_code == 401
    assert client.get("/healthz").status_code == 200


def test_full_job_flow_builds_valid_record(settings, auth):
    client, app, extractor = make(settings, [nameplate_out(), damage_out(), note_out()])
    assert client.put("/v1/jobs/job-1", headers=auth, json=job_body()).status_code == 200
    img1, img2 = jpeg((10, 10, 10)), jpeg((200, 10, 10))
    assert put_capture(client, auth, "cap-np", "NAMEPLATE", img1).status_code == 201
    assert put_capture(client, auth, "cap-dmg", "DAMAGE", img2).status_code == 201
    assert put_capture(client, auth, "cap-note", "NOTE").status_code == 201

    app.state.worker.drain()
    assert client.post("/v1/jobs/job-1/finalize", headers=auth).status_code == 200
    record = client.get("/v1/jobs/job-1/record", headers=auth).json()
    validate_record(record)

    assert record["processing_status"] == "complete"
    assert record["session_id"] == "walk-1"
    assert len(record["observations"]["nameplates"]) == 1
    np = record["observations"]["nameplates"][0]
    assert np["serial_number"]["value"] == "1824A012345"
    # Printed date absent; decoded from the A.O. Smith serial (YYWW) and marked inferred.
    assert np["manufacture_date"]["value"] == "2018-06"
    assert np["manufacture_date"]["status"] == "inferred"
    dmg = record["observations"]["damages"][0]
    assert dmg["room"] == {**dmg["room"], "value": "kitchen", "status": "from_voice"}
    codes = {li["code"] for li in record["estimate"]["line_items"]}
    assert {"DRY-RR", "PAINT", "WTR-INSP", "SUBFL-REP", "DEBRIS"} <= codes
    assert all(li["approximate"] and li["quantity_basis"] != "measured" for li in record["estimate"]["line_items"])
    session = record["sessions"][0]
    assert session["disconnects"][0]["restored_at"] is not None
    assert session["disconnects"][0]["reconnect_attempts"] == 1
    assert session["pauses"][0]["resumed_at"] is not None
    assert record["metrics"]["extraction_cost_usd"] > 0
    assert [c[2] for c in extractor.calls] == [True, True, False]  # images sent for photos only


def test_duplicate_upload_is_idempotent_and_conflicts_are_rejected(settings, auth):
    client, app, extractor = make(settings, [damage_out()])
    client.put("/v1/jobs/job-1", headers=auth, json=job_body())
    img = jpeg()
    assert put_capture(client, auth, "cap-1", "DAMAGE", img).status_code == 201
    # Phone retried after a timeout: same id, same bytes.
    second = put_capture(client, auth, "cap-1", "DAMAGE", img)
    assert second.status_code == 200 and second.json()["status"] == "duplicate"
    # Same id, different bytes: never overwrite evidence.
    assert put_capture(client, auth, "cap-1", "DAMAGE", jpeg((0, 255, 0))).status_code == 409
    app.state.worker.drain()
    assert len(extractor.calls) == 1  # extracted once despite three uploads
    caps = client.get("/v1/jobs/job-1/status", headers=auth).json()
    assert caps["captures"] == 1


def test_corrupted_upload_is_rejected(settings, auth):
    client, _, _ = make(settings, [])
    client.put("/v1/jobs/job-1", headers=auth, json=job_body())
    img = jpeg()
    meta = capture_meta("cap-x", "DAMAGE", img)
    r = client.put("/v1/captures/cap-x", headers=auth, data={"metadata": meta}, files={"image": ("x.jpg", img[:-10], "image/jpeg")})
    assert r.status_code == 422


def test_capture_before_job_asks_phone_to_retry(settings, auth):
    client, _, _ = make(settings, [])
    assert put_capture(client, auth, "cap-early", "NOTE").status_code == 409


def test_superseded_photos_are_stored_but_not_extracted(settings, auth):
    client, app, extractor = make(settings, [damage_out()])
    client.put("/v1/jobs/job-1", headers=auth, json=job_body())
    put_capture(client, auth, "cap-old", "DAMAGE", jpeg((1, 2, 3)), superseded_by="cap-new")
    put_capture(client, auth, "cap-new", "DAMAGE", jpeg((4, 5, 6)), retake_count=1)
    app.state.worker.drain()
    assert len(extractor.calls) == 1
    client.post("/v1/jobs/job-1/finalize", headers=auth)
    record = client.get("/v1/jobs/job-1/record", headers=auth).json()
    assert len(record["captures"]) == 2
    assert len(record["observations"]["damages"]) == 1
    assert record["observations"]["damages"][0]["capture_id"] == "cap-new"


def test_transient_failure_is_retried_then_succeeds(settings, auth):
    client, app, extractor = make(settings, ["rate_limited: 429", damage_out()])
    client.put("/v1/jobs/job-1", headers=auth, json=job_body())
    put_capture(client, auth, "cap-1", "DAMAGE", jpeg())
    app.state.worker.drain(timeout_s=10)
    client.post("/v1/jobs/job-1/finalize", headers=auth)
    record = client.get("/v1/jobs/job-1/record", headers=auth).json()
    assert record["captures"][0]["processing"]["status"] == "done"
    assert len(extractor.calls) == 2


def test_refusal_is_recorded_and_record_is_partial(settings, auth):
    client, app, _ = make(settings, ["refused", note_out()])
    client.put("/v1/jobs/job-1", headers=auth, json=job_body())
    put_capture(client, auth, "cap-1", "DAMAGE", jpeg())
    put_capture(client, auth, "cap-2", "NOTE")
    app.state.worker.drain()
    client.post("/v1/jobs/job-1/finalize", headers=auth)
    record = client.get("/v1/jobs/job-1/record", headers=auth).json()
    validate_record(record)
    assert record["processing_status"] == "partial"
    failed = next(c for c in record["captures"] if c["capture_id"] == "cap-1")
    assert failed["processing"] == {**failed["processing"], "status": "failed", "error": "refused"}


def test_record_before_finalize_says_capturing(settings, auth):
    client, _, _ = make(settings, [])
    client.put("/v1/jobs/job-1", headers=auth, json=job_body())
    record = client.get("/v1/jobs/job-1/record", headers=auth).json()
    assert record["processing_status"] == "capturing"
    assert record["estimate"]["line_items"] == []
