"""SQLite storage. One file, no server: the back office runs on a laptop for this prototype."""

from __future__ import annotations

import json
import sqlite3
import threading
import time
from pathlib import Path
from typing import Any

SCHEMA = """
CREATE TABLE IF NOT EXISTS jobs (
  job_id TEXT PRIMARY KEY,
  title TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  device_json TEXT NOT NULL,
  walkthroughs_json TEXT NOT NULL,
  finalized_at INTEGER,
  updated_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS captures (
  capture_id TEXT PRIMARY KEY,
  job_id TEXT NOT NULL,
  meta_json TEXT NOT NULL,
  image_path TEXT,
  image_sha256 TEXT,
  received_at INTEGER NOT NULL,
  upload_count INTEGER NOT NULL DEFAULT 1
);
CREATE INDEX IF NOT EXISTS captures_job ON captures(job_id);
CREATE TABLE IF NOT EXISTS extractions (
  capture_id TEXT PRIMARY KEY,
  status TEXT NOT NULL,              -- pending | processing | done | failed | skipped
  attempts INTEGER NOT NULL DEFAULT 0,
  model TEXT,
  fields_json TEXT,
  raw_text TEXT,
  error TEXT,
  input_tokens INTEGER,
  output_tokens INTEGER,
  latency_ms INTEGER,
  cost_usd REAL,
  started_at INTEGER,
  finished_at INTEGER
);
"""


def now_ms() -> int:
    return int(time.time() * 1000)


class Database:
    def __init__(self, path: Path):
        path.parent.mkdir(parents=True, exist_ok=True)
        self._conn = sqlite3.connect(str(path), check_same_thread=False, isolation_level=None)
        self._conn.row_factory = sqlite3.Row
        self._conn.execute("PRAGMA journal_mode=WAL")
        self._conn.executescript(SCHEMA)
        self._lock = threading.Lock()

    def _q(self, sql: str, args: tuple = ()) -> list[sqlite3.Row]:
        with self._lock:
            return self._conn.execute(sql, args).fetchall()

    # jobs -------------------------------------------------------------------------------------
    def upsert_job(self, job_id: str, title: str, created_at: int, device: dict, walkthroughs: list[dict]) -> None:
        self._q(
            """INSERT INTO jobs(job_id, title, created_at, device_json, walkthroughs_json, updated_at)
               VALUES(?,?,?,?,?,?)
               ON CONFLICT(job_id) DO UPDATE SET title=excluded.title, device_json=excluded.device_json,
                 walkthroughs_json=excluded.walkthroughs_json, updated_at=excluded.updated_at""",
            (job_id, title, created_at, json.dumps(device), json.dumps(walkthroughs), now_ms()),
        )

    def finalize_job(self, job_id: str) -> bool:
        rows = self._q("UPDATE jobs SET finalized_at = COALESCE(finalized_at, ?) WHERE job_id = ? RETURNING job_id", (now_ms(), job_id))
        return bool(rows)

    def job(self, job_id: str) -> dict[str, Any] | None:
        rows = self._q("SELECT * FROM jobs WHERE job_id = ?", (job_id,))
        if not rows:
            return None
        r = dict(rows[0])
        r["device"] = json.loads(r.pop("device_json"))
        r["walkthroughs"] = json.loads(r.pop("walkthroughs_json"))
        return r

    def jobs(self) -> list[dict[str, Any]]:
        return [
            dict(r)
            for r in self._q(
                """SELECT j.job_id, j.title, j.created_at, j.finalized_at,
                     (SELECT COUNT(*) FROM captures c WHERE c.job_id = j.job_id) AS captures,
                     (SELECT COUNT(*) FROM captures c JOIN extractions e USING(capture_id)
                        WHERE c.job_id = j.job_id AND e.status IN ('pending','processing')) AS pending
                   FROM jobs j ORDER BY j.created_at DESC"""
            )
        ]

    # captures ---------------------------------------------------------------------------------
    def capture(self, capture_id: str) -> dict[str, Any] | None:
        rows = self._q("SELECT * FROM captures WHERE capture_id = ?", (capture_id,))
        return dict(rows[0]) if rows else None

    def insert_capture(self, capture_id: str, job_id: str, meta: dict, image_path: str | None, sha256: str | None, needs_extraction: bool) -> None:
        with self._lock:
            self._conn.execute("BEGIN")
            try:
                self._conn.execute(
                    "INSERT INTO captures(capture_id, job_id, meta_json, image_path, image_sha256, received_at) VALUES(?,?,?,?,?,?)",
                    (capture_id, job_id, json.dumps(meta), image_path, sha256, now_ms()),
                )
                self._conn.execute(
                    "INSERT INTO extractions(capture_id, status) VALUES(?, ?)",
                    (capture_id, "pending" if needs_extraction else "skipped"),
                )
                self._conn.execute("COMMIT")
            except Exception:
                self._conn.execute("ROLLBACK")
                raise

    def update_capture_meta(self, capture_id: str, meta: dict) -> None:
        """Re-upload of a known capture (e.g. superseded_by set later): metadata only, no re-extraction."""
        self._q("UPDATE captures SET meta_json = ?, upload_count = upload_count + 1 WHERE capture_id = ?", (json.dumps(meta), capture_id))

    def captures_for_job(self, job_id: str) -> list[dict[str, Any]]:
        out = []
        for r in self._q(
            """SELECT c.*, e.status, e.model, e.fields_json, e.error, e.input_tokens, e.output_tokens,
                      e.latency_ms, e.cost_usd, e.finished_at, e.attempts
               FROM captures c JOIN extractions e USING(capture_id) WHERE c.job_id = ? ORDER BY c.received_at""",
            (job_id,),
        ):
            d = dict(r)
            d["meta"] = json.loads(d.pop("meta_json"))
            d["fields"] = json.loads(d.pop("fields_json")) if d.get("fields_json") else None
            out.append(d)
        return out

    # extraction queue -------------------------------------------------------------------------
    def claim_pending(self) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                """UPDATE extractions SET status='processing', started_at=?, attempts=attempts+1
                   WHERE capture_id = (SELECT capture_id FROM extractions WHERE status='pending' ORDER BY rowid LIMIT 1)
                   RETURNING capture_id, attempts""",
                (now_ms(),),
            ).fetchone()
        if row is None:
            return None
        cap = self.capture(row["capture_id"])
        assert cap is not None
        cap["meta"] = json.loads(cap.pop("meta_json"))
        cap["attempts"] = row["attempts"]
        return cap

    def finish_extraction(self, capture_id: str, status: str, model: str | None, fields: dict | None, raw_text: str | None,
                          error: str | None, input_tokens: int, output_tokens: int, latency_ms: int, cost: float) -> None:
        self._q(
            """UPDATE extractions SET status=?, model=?, fields_json=?, raw_text=?, error=?, input_tokens=COALESCE(input_tokens,0)+?,
                 output_tokens=COALESCE(output_tokens,0)+?, latency_ms=?, cost_usd=COALESCE(cost_usd,0)+?, finished_at=? WHERE capture_id=?""",
            (status, model, json.dumps(fields) if fields is not None else None, raw_text, error, input_tokens, output_tokens, latency_ms, cost, now_ms(), capture_id),
        )

    def requeue_stale(self, older_than_ms: int = 10 * 60_000) -> int:
        """Server restarted mid-extraction: put 'processing' rows back in the queue."""
        rows = self._q("UPDATE extractions SET status='pending' WHERE status='processing' AND started_at < ? RETURNING capture_id", (now_ms() - older_than_ms,))
        return len(rows)

    def metrics(self) -> dict[str, Any]:
        r = self._q(
            """SELECT COUNT(*) AS extractions, SUM(cost_usd) AS cost_usd, SUM(input_tokens) AS input_tokens,
                      SUM(output_tokens) AS output_tokens, AVG(latency_ms) AS avg_latency_ms,
                      SUM(status='failed') AS failed, SUM(status IN ('pending','processing')) AS pending
               FROM extractions WHERE status != 'skipped'"""
        )[0]
        jobs = self._q("SELECT COUNT(*) AS n FROM jobs")[0]["n"]
        d = dict(r)
        d["jobs"] = jobs
        d["cost_per_job_usd"] = (d["cost_usd"] or 0) / jobs if jobs else None
        return d
