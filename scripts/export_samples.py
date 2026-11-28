#!/usr/bin/env python3
"""Copy real job records from the running back office into samples/ for the submission.

  backend/.venv/bin/python scripts/export_samples.py            # lists jobs
  backend/.venv/bin/python scripts/export_samples.py <job_id>... # writes samples/job_record_<n>.json

Only export walk-throughs you actually did, processed with the real extractor (the record's
captures[].processing.model must not be "fake").
"""

from __future__ import annotations

import json
import os
import sys
import urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
BASE = os.environ.get("FIELDCAPTURE_URL", "http://127.0.0.1:8000")
TOKEN = os.environ.get("FIELDCAPTURE_TOKEN", "dev-token")


def get(path: str):
    req = urllib.request.Request(BASE + path, headers={"Authorization": f"Bearer {TOKEN}"})
    with urllib.request.urlopen(req) as r:
        return json.loads(r.read())


def main() -> None:
    if len(sys.argv) == 1:
        for j in get("/v1/jobs"):
            print(f"{j['job_id']}  {j['title']}  captures={j['captures']} pending={j['pending']} finalized={bool(j['finalized_at'])}")
        return
    out = REPO / "samples"
    out.mkdir(exist_ok=True)
    for n, job_id in enumerate(sys.argv[1:], start=1):
        record = get(f"/v1/jobs/{job_id}/record")
        models = {c["processing"]["model"] for c in record["captures"] if c["processing"]["model"]}
        if "fake" in models:
            sys.exit(f"{job_id} was processed by the offline extractor; re-run it with a real key before exporting")
        path = out / f"job_record_{n}.json"
        path.write_text(json.dumps(record, indent=2) + "\n")
        print(f"wrote {path.relative_to(REPO)} ({record['processing_status']}, {len(record['captures'])} captures, models {sorted(models)})")


if __name__ == "__main__":
    main()
