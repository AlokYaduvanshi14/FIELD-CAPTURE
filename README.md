# FieldCapture: hands-free field capture on AI glasses

An Android app on Meta's **Wearables Device Access Toolkit (DAT) 1.1.0** that turns a technician's spoken walk-through into a validated JSON job record with draft estimate line items. It is developed and demonstrated on **Mock Device Kit**: no glasses needed.

**Just want to try it? See [TRY_IT.md](TRY_IT.md). On Windows with VS Code: [docs/windows_vscode.md](docs/windows_vscode.md).**

> "capture nameplate" → "capture damage, kitchen, north wall" → "note: subfloor soft by the cabinet" → job record with extracted fields (each with a confidence score), evidence photos, session history and draft line items.

## Architecture
```mermaid
flowchart LR
  subgraph Glasses["Glasses (Mock Device Kit today)"]
    CAM[Camera stream + capturePhoto]
    TOUCH[Cap-touch: tap = pause/resume, hold = stop]
  end
  subgraph Phone["Android app"]
    GA["glasses/ DatGlassesDevice<br/>only DAT importer · link watchdog"]
    MIC["Phone mic → SpeechRecognizer"]
    PARSE["core/ CommandParser + CommandPolicy"]
    SM["core/ WalkthroughStateMachine"]
    CC["CaptureCoordinator<br/>hold-steady → photo → QualityEvaluator → retake"]
    STORE[("Room + evidence JPEGs<br/>journal · captures · outbox")]
    SYNC["SyncEngine + WorkManager<br/>idempotent, backoff, offline-first"]
    TTS["TTS / earcons"]
  end
  subgraph Back["Back office (FastAPI + SQLite)"]
    API["/v1 API"] --> W["Claude extraction<br/>+ validators"] --> EST["Estimation rules<br/>15 codes"] --> REC["JobRecord<br/>schema-validated"]
  end
  CAM --> GA
  TOUCH --> GA
  GA <--> SM
  MIC --> PARSE --> SM
  PARSE --> CC
  GA --> CC --> STORE
  SM --> STORE
  SM --> TTS
  CC --> TTS
  STORE --> SYNC -->|when online| API
  REC -->|record, cached offline| Phone
```
Module boundaries and the full path of one capture are in [docs/architecture.md](docs/architecture.md).

## What works (verified on a Redmi 10, Android 13)
| Area | State | Evidence |
|---|---|---|
| DAT session lifecycle: start, pause/resume (cap-touch and voice), stop | ✅ | `MockGlassesConnectivityTest`, `WalkthroughRecoveryTest` |
| Recovery from power loss and folding, mid-walk, into the same walk-through; tap-and-hold suspends; restore after the app is killed (camera never restarts by itself) | ✅ | `WalkthroughRecoveryTest` (5 cases) |
| Link-loss watchdog for a DAT case where the session never reports STOPPED | ✅ | `BackendEndToEndTest`; [sdk_findings](docs/sdk_findings.md) |
| Voice commands (3 required, plus pause, resume, end, retake), parser independent of the speech engine | ✅ | 18 parser/policy tests (about 80 utterances), `VoiceCaptureTest` |
| On-device quality check: auto-retry on blur, spoken retake prompts | ✅ code and tests · ⏳ thresholds still to be fitted on the real dataset | `QualityEngineTest`, `eval/calibrate_quality.py` |
| Extraction with a confidence score per field, plus validation rules | ✅ pipeline and tests · ⏳ accuracy waits on the dataset and an API key | backend `test_rules.py`, `eval/run_eval.py` |
| JSON job record, published schema, 15 line-item codes, deterministic estimation | ✅ | `schema/job_record.schema.json`, `config/line_items.yaml` |
| Offline queue: saved locally first, idempotent upload, retry with backoff, nothing lost | ✅ | `SyncEngineTest` (4 cases), backend `test_api.py` |
| Whole loop: voice → mock glasses → quality → storage → offline queue → back office → record on the phone | ✅ with the offline extractor | `BackendEndToEndTest` |

Tests: **57** pure-Kotlin unit tests, **15** instrumented tests on the phone (real DAT plus Mock Device Kit), **31** backend tests and **7** eval-scoring tests.

**Not done yet** (each needs something only you can provide; see the end of this file): the 40+ photo dataset and its accuracy numbers, fitted quality thresholds, real extraction with an Anthropic key, three sample records from real walk-throughs, the demo video, and a voice trial with real speech.

## Setup (about 10 minutes)
Requirements: macOS or Linux, JDK 17+, Python 3.11+, the Android SDK (platform 36; Android Studio or the command-line tools), and an Android 12+ phone with USB debugging on.

**1. Back office**
```bash
cd backend && python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
```
```bash
cp backend/.env.example backend/.env
```
Set `ANTHROPIC_API_KEY` in `backend/.env`, or `FIELDCAPTURE_EXTRACTOR=fake` to run without a key (images aren't read in that mode).
```bash
cd backend && .venv/bin/python -m fieldcapture_backend.api
```

**2. App**
```bash
cd android && echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties && ./gradlew :app:installDebug
```
```bash
adb reverse tcp:8000 tcp:8000
```
That lets the phone reach the laptop's back office over USB. On Wi-Fi instead, set `backend_url=http://<laptop-ip>:8000` in `android/local.properties`, or edit it on the Diagnostics screen.

**3. Use it**
1. Open FieldCapture and grant the permissions.
2. On the **Device** tab, tap **Pair + wear**. Mock Device Kit simulates the glasses and the back camera stands in for the glasses camera.
3. Say *"start walk-through"*, then the commands.
4. *"end walk-through"* uploads and finalises the job. Open it from **Home** to see Observations, Estimate and the raw Record.

> Xiaomi phones: if `installDebug` fails with `INSTALL_FAILED_USER_RESTRICTED`, turn on **Install via USB** and **USB debugging (Security settings)** in Developer options, and accept the on-phone prompt.

## Tests
```bash
cd android && ./gradlew :core:test
```
```bash
cd android && ./gradlew :app:connectedDebugAndroidTest
```
```bash
cd backend && .venv/bin/python -m pytest -q
```
```bash
backend/.venv/bin/python -m pytest eval/test_scoring.py -q
```
- **`:core:test`:** JVM tests, no device or SDK needed.
- **`connectedDebugAndroidTest`:** on-device tests. The end-to-end one needs the back office running and `adb reverse`; it skips itself otherwise.
- **Backend tests:** use a scripted model, so no API key is needed.

## Evaluation
```bash
backend/.venv/bin/python eval/run_eval.py --dry-run
```
```bash
backend/.venv/bin/python eval/calibrate_quality.py
```
```bash
backend/.venv/bin/python eval/run_eval.py
```
```bash
backend/.venv/bin/python eval/run_eval.py --variant glasses
```
```bash
backend/.venv/bin/python eval/run_eval.py --model claude-haiku-5-5 --max-side 1024
```
In order:
1. Check the labels. Costs nothing.
2. Fit the on-device thresholds into `config/quality_thresholds.json`.
3. Run Opus 5.5 on the full photos.
4. Run the same photos degraded to glasses-stream quality.
5. Try a cost-cut candidate.

Model answers are cached in `eval/cache/`, so reports can be reproduced without a key. Write-up: [docs/eval_report.md](docs/eval_report.md).

## Repository
```
android/core         pure Kotlin: walk-through state machine, command parser/policy, quality metrics, sync policy
android/glasses      the only module importing DAT: DatGlassesDevice, MockGlassesController
android/app          Compose UI (8 screens), Room, voice, capture coordinator, foreground service, WorkManager sync
android/quality-cli  on-device quality metrics over a folder (threshold calibration)
backend/             FastAPI back office: extraction (Claude), validators, estimation, job records
config/              line_items.yaml (15 codes), quality_thresholds.json (bundled into the APK)
schema/              job_record.schema.json (generated from the Pydantic models; a test keeps it in sync)
eval/                dataset/, run_eval.py, calibrate_quality.py, reports/, cache/
docs/                architecture, sdk_findings, decisions, research_memo, eval_report, cost_latency, demo_script
scripts/             export_samples.py (real job records -> samples/)
```

## Key decisions ([full list](docs/decisions.md))
- **The walk-through is separate from the DAT session.** DAT sessions are terminal once stopped, so every drop opens a new session inside the same job.
- **Photos are never queued for later.** Notes still work while the glasses reconnect. A bad photo is kept, flagged, and can be replaced by a retake. Evidence is never thrown away.
- **The phone mic is used for voice.** MDK has no audio path, the glasses mic reaches phones over Bluetooth HFP outside DAT, and DAT audio/ASR are experimental.
- **Estimation is deterministic rules**, so it's auditable. Quantities are labelled `visual_estimate` or `allowance`, never measured.
- **Model:** Claude Opus 5.5 at low effort, with structured outputs and server-side refusal fallbacks enabled (`FIELDCAPTURE_FALLBACKS=0` disables them). The eval measures Haiku 5.5 and smaller images as cost cuts.

## Known limitations
- **Mock Device Kit's limits.** MDK photos from the phone-camera feed are 480×640, and MDK ignores the requested stream size and fps. Mock captures prove the pipeline works, not accuracy; accuracy is measured on full-resolution photos plus a "glasses" variant of them.
- **Raw DAT frames stop when the app is backgrounded**, so the screen stays on during a walk-through. With the screen off, voice and the session survive (foreground service), but live quality gating doesn't.
- **On the test phone, voice needs signal** until offline English is installed: the on-device recognizer reports `LANGUAGE_UNAVAILABLE`.
- **Developer Mode registration ID.** DAT logs "Failed to read metadata" for the Developer Mode ID `0`. MDK is unaffected. Untested on real glasses.
- **The back office is a prototype:** one laptop, SQLite, a static bearer token, cleartext HTTP.

## With two more weeks
1. A week with five technicians on real glasses: measure usable-frame rate, voice command accuracy over HFP, and how often drops happen.
2. A compressed stream with an in-app HEVC decode, so live quality checks work with the screen off. Then the glasses' own speech (`mwdat-speech`) once DAT publishes it.
3. Size estimation against detected reference objects (outlets, doors), and a study of error against a tape measure.
4. Batch extraction for non-urgent jobs (50% cost), plus prompt caching.
5. Multi-user auth, HTTPS, a cloud deploy, and a review screen where the back office corrects fields; those corrections feed the eval set.

## AI tools used
Claude Code (Claude Opus 5.5) for SDK research, planning and most code. Every DAT API call was checked against Meta's Android samples and the API reference, compiled against the real 1.1.0 artifacts, and exercised on the phone. Meta's `mwdat-android` skills were read from the official repository. Extraction uses Claude Opus 5.5 through the Anthropic API.

## What's left (needs you)
1. **Dataset:** about 48 of your own photos per [the shot list](docs/capture_shot_list.md), labelled in `eval/dataset/labels.csv`.
2. **An `ANTHROPIC_API_KEY`** in `backend/.env`. The eval plus three walk-throughs should cost under $10.
3. **Three real walk-throughs** with the real extractor, then `scripts/export_samples.py <job ids>`.
4. **The five-minute demo video:** [docs/demo_script.md](docs/demo_script.md).
