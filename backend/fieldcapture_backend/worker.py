"""Background extraction: one worker thread drains the queue in arrival order. Transient failures
(connection, rate limit, 5xx) are retried with backoff; permanent ones (refusal, invalid output
after retries) are recorded as failed, and the record is still built ("partial"). Nothing is
dropped."""

from __future__ import annotations

import logging
import threading
import time
from pathlib import Path

from .db import Database
from .extraction import extract_damage, extract_nameplate, extract_note
from .llm import Extractor

log = logging.getLogger("fieldcapture.worker")

MAX_ATTEMPTS = 3
TRANSIENT_PREFIXES = ("connection", "rate_limited", "api_5", "api_408", "api_409", "api_429", "invalid_output", "no text block")


class ExtractionWorker:
    def __init__(self, db: Database, extractor: Extractor, evidence_dir: Path, idle_sleep_s: float = 0.5):
        self.db = db
        self.extractor = extractor
        self.evidence_dir = evidence_dir
        self.idle_sleep_s = idle_sleep_s
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def start(self) -> None:
        n = self.db.requeue_stale(older_than_ms=0)
        if n:
            log.info("requeued %d interrupted extractions", n)
        self._thread = threading.Thread(target=self._loop, name="extraction-worker", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._thread:
            self._thread.join(timeout=5)

    def _loop(self) -> None:
        while not self._stop.is_set():
            if not self.process_one():
                self._stop.wait(self.idle_sleep_s)

    def process_one(self) -> bool:
        """Processes the next pending capture. Returns False if the queue was empty."""
        cap = self.db.claim_pending()
        if cap is None:
            return False
        m = cap["meta"]
        kind = m["type"]
        try:
            if kind == "NOTE":
                result = extract_note(self.extractor, m.get("note_text") or "", m.get("room"), m.get("room_inferred", False), m.get("asr_confidence"))
            else:
                image = Path(cap["image_path"]).read_bytes() if cap.get("image_path") else None
                if image is None:
                    self.db.finish_extraction(cap["capture_id"], "failed", None, None, None, "no image uploaded", 0, 0, 0, 0.0)
                    return True
                if kind == "NAMEPLATE":
                    result = extract_nameplate(self.extractor, image, m.get("room"), m.get("room_inferred", False), m.get("asr_confidence"))
                else:
                    result = extract_damage(self.extractor, image, m.get("room"), m.get("surface"), m.get("room_inferred", False), m.get("asr_confidence"))
        except Exception as e:  # a bug must not wedge the queue
            log.exception("extraction crashed for %s", cap["capture_id"])
            self.db.finish_extraction(cap["capture_id"], "failed", self.extractor.model, None, None, f"crash: {e}", 0, 0, 0, 0.0)
            return True

        llm = result.llm
        if result.fields is not None:
            status, error = "done", None
        elif llm.error and llm.error.startswith(TRANSIENT_PREFIXES) and cap["attempts"] < MAX_ATTEMPTS:
            status, error = "pending", llm.error  # back in the queue
            time.sleep(min(2 ** cap["attempts"], 10))
        else:
            status, error = "failed", llm.error or "unknown"
        self.db.finish_extraction(cap["capture_id"], status, llm.model, result.fields, llm.raw_text, error,
                                  llm.input_tokens, llm.output_tokens, llm.latency_ms, llm.cost_usd)
        log.info("%s %s -> %s (%d ms, $%.4f)%s", kind, cap["capture_id"][:8], status, llm.latency_ms, llm.cost_usd, f" {error}" if error else "")
        return True

    def drain(self, timeout_s: float = 30) -> None:
        """Tests/CLI: process until the queue is empty."""
        deadline = time.monotonic() + timeout_s
        while time.monotonic() < deadline and self.process_one():
            pass
