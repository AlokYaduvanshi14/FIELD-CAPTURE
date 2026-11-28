# Architecture

```mermaid
flowchart LR
  subgraph Glasses["Glasses (Mock Device Kit today)"]
    CAM[Camera stream + capturePhoto]
    TOUCH[Cap-touch: tap = pause/resume, hold = stop]
  end
  subgraph Phone["Android app (Kotlin)"]
    direction TB
    GA["glasses/ DatGlassesDevice<br/>only module importing DAT 1.1.0<br/>session · stream · link watchdog"]
    MIC["Phone mic → SpeechRecognizer<br/>(on-device preferred, muted while TTS)"]
    PARSE["core/ CommandParser + CommandPolicy"]
    SM["core/ WalkthroughStateMachine<br/>reconnect · suspend · restore"]
    CC["CaptureCoordinator<br/>hold-steady gate → photo → core/ QualityEvaluator<br/>auto-retry on blur · retake prompt"]
    STORE[("Room: jobs · walkthroughs · journal ·<br/>captures · voice_events · outbox<br/>+ evidence JPEGs (fsync+rename)")]
    SYNC["SyncEngine + WorkManager<br/>idempotent uploads, backoff, survives reboot"]
    TTS["TTS + earcons → glasses speakers (A2DP)"]
    UI["8 screens: Home · Device · Session · Captures ·<br/>Job (Observations · Estimate · Record) · Diagnostics"]
  end
  subgraph Back["Back office (Python, FastAPI, SQLite)"]
    API["/v1 API<br/>PUT job · PUT capture (id+sha256 idempotent) · finalize · record"]
    W["Extraction worker<br/>Claude (structured outputs) → validators"]
    EST["Estimation rules<br/>config/line_items.yaml (15 codes)"]
    REC["JobRecord builder<br/>validated vs schema/job_record.schema.json"]
  end
  EVAL["eval/run_eval.py<br/>same extraction code"] --> W
  QCLI["android/quality-cli<br/>same quality code"] --> CC
  CAM --> GA
  TOUCH --> GA
  GA <--> SM
  MIC --> PARSE --> SM
  PARSE --> CC
  GA --> CC --> STORE
  SM --> STORE
  SM --> TTS
  CC --> TTS
  STORE --> SYNC -->|HTTP when online| API
  API --> W --> EST --> REC
  REC -->|record JSON, cached offline| UI
  STORE --- UI
```

## One capture, end to end
1. The technician says *"capture damage, kitchen, north wall"*. `SpeechRecognizer` returns n-best text, and `CommandParser.parseBest` picks the first alternative that parses into a full command.
2. `CommandPolicy` checks the walk-through state:
   - **Glasses connected:** go ahead.
   - **Reconnecting:** the photo is refused. Notes still work.
   - **Paused:** only "resume" or "end" is accepted.
   - **Room not given:** the last room carries over.
3. An earcon plays straight away. `CaptureCoordinator` waits up to 1.5 s for two still stream frames (motion < threshold), then calls `Stream.capturePhoto()`.
4. `QualityEvaluator` scores the photo (sharpness, exposure, glare, contrast, framing) with the shipped thresholds.
   - **Blur only:** it retakes automatically, up to 3 shots.
   - **Darkness, glare or framing:** it speaks an instruction instead, because retrying won't help.
   - **Either way:** the best shot is saved. A failing shot is saved as `RETAKE_SUGGESTED`.
5. The JPEG is written with temp file + fsync + rename, then a Room row with a phone-generated UUID, then an outbox row. TTS confirms ("Damage captured: north wall, kitchen.").
6. When there's a network, WorkManager runs `SyncEngine`. Items go in order: `PUT /v1/jobs/{id}` (session and journal), then `PUT /v1/captures/{uuid}` (multipart: metadata plus JPEG), then `POST finalize`. Retries are idempotent: the same id and bytes give 200 "duplicate", different bytes give 409.
7. On the server, the worker calls Claude with a strict JSON schema, validates the output with Pydantic, and applies the rules: format checks, model/serial swap, serial-date decoding, area consistency, image issues. Each rule lowers confidence and records a flag.
8. `GET /v1/jobs/{id}/record` rebuilds the record every time from the uploads, extractions, journal and estimation rules. It is validated against the JSON Schema and cached on the phone for offline viewing.

## Boundaries that keep it testable
| Boundary | Why |
|---|---|
| `:core` is pure Kotlin | The state machine, parser, policy, quality metrics and sync policy run as JVM unit tests (57), and `quality-cli` calibrates with the exact shipped code. |
| `:glasses` is the only module importing `com.meta.wearable.*` | SDK quirks (stop-reason inference, the link watchdog, the YUV layout) stay in one place. Moving to real glasses or a newer DAT touches only this module. |
| Extraction is a library used by both the server and the eval | Eval numbers measure exactly what runs in production. |
| Estimation is deterministic rules, not an LLM | Every line item has a rationale and cites the observation behind it, so an estimator can audit it. |
