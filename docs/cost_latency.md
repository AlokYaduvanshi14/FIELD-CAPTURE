# Stretch goal: cost and latency

Every stage is timestamped, so the delay from capture to job record breaks down by stage and the cost is computed from actual token usage. **Measured** and **projected** numbers are kept apart. Projections are labelled and get replaced by measurements once the eval has run with an API key.

## What is measured, where
| Stage | Measured by | Where it shows |
|---|---|---|
| Voice command → photo saved on phone | `captures.command_at` → `captured_at` | Room, job record `captures[]`, logcat `FieldCapture:Capture` |
| Hold-steady wait, quality attempts | `CaptureOutcome.steadyWaitMs`, `capture_attempts` | logcat, record `quality.attempts` |
| Upload time and size per capture | `outbox.upload_ms`, `bytes` | Diagnostics screen |
| Phone capture → server receipt (includes offline time) | `received_at − captured_at` | record `metrics.upload_received_lag_ms_p50` |
| Model latency, input/output tokens, cost per call | `response.usage` × price table (`backend/fieldcapture_backend/pricing.py`) | `extractions` table, record `captures[].processing`, `/v1/metrics` |
| Capture → extraction finished | `finished_at − captured_at` | record `metrics.capture_to_record_ms_p50` |
| Cost per job | sum over captures | record `metrics.extraction_cost_usd`, `/v1/metrics.cost_per_job_usd` |

## Measured so far (Redmi 10, Mock Device Kit; no API key yet)
| Measurement | Value | Source |
|---|---|---|
| `Stream.capturePhoto` round trip, phone-camera feed | 1,020–1,367 ms (n=9) | Device screen, 2026-11-28 |
| Voice command → photo saved, file feed, no quality gate | 71–131 ms | `VoiceCaptureTest` log |
| Voice command → photo saved, with hold-steady gate and quality check | 392–774 ms | `BackendEndToEndTest` / `VoiceCaptureTest` log |
| New DAT session after a drop → streaming | 85–300 ms | `WalkthroughRecoveryTest` log |
| Link-loss watchdog recovery | 3.0 s grace + 0.3 s reconnect | `BackendEndToEndTest` log |
| Full job (3 captures) upload + finalize + record over USB, after the walk | 5 outbox items in one pass, about 0.4 s | `BackendEndToEndTest` log |

## Projected model cost (to be replaced by measurements)
Image tokens ≈ width × height / 750, so a 720×1280 frame is about 1,230 tokens. Assumptions per photo call: about 700 prompt and schema tokens, and about 600 output tokens including low-effort thinking. Claude Opus 5.5 costs $4 per million input tokens and $20 per million output tokens.

| | input tok | output tok | cost |
|---|---|---|---|
| photo extraction (Opus 5.5, 720×1280) | ~1,930 | ~600 | **~$0.020** |
| voice note (text only) | ~700 | ~300 | ~$0.009 |
| job: 2 nameplates + 6 damage + 4 notes | | | **~$0.20 projected** |

The eval reports measured cost per call by kind, and the projected cost per job with this same mix.

## Cutting cost in half: candidates, each measured on the same dataset
| Lever | Expected effect | How it's measured | Risk |
|---|---|---|---|
| Send images at long side 1024 (or 768) | image tokens ↓ 36–64% for full-res phone photos; none for 720p glasses frames | `run_eval.py --max-side 1024` | small text gets lost: watch serial precision |
| Claude Haiku 5.5 for damage photos, Opus only for nameplates | damage calls ↓ about 97% on price | `run_eval.py --model claude-haiku-5-5`, damage fields only | damage_type and area accuracy |
| Crop nameplates to the text region on the phone before upload | image tokens ↓ 50–80% | needs on-device text detection (not built) | cut-off text |
| Message Batches API for jobs reviewed the next day | all calls −50% | price table (`pricing.BATCH_DISCOUNT`) | results within hours, not seconds |
| Skip extraction of superseded retakes | already done | `test_superseded_photos_are_stored_but_not_extracted` | – |

**Plan:** pick the cheapest combination whose precision on serial and model stays within 2 points of the Opus full-image baseline. ⏳ The decision table goes here once `eval/reports/` has the runs.

## Cutting latency in half
Capture → record is dominated by model latency (projected 4–10 s per photo call), not the phone (under 1 s) or upload (under 0.5 s on Wi-Fi).
- The worker processes one capture at a time. Parallel calls (bounded at 4) would bring a full job's wall time close to a single call's. That's a code change, not a trade-off. ⏳ To measure.
- Low effort is already the setting. Haiku cuts per-call latency further, if its accuracy holds (above).
