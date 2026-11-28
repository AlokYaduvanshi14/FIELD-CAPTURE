# Decisions, assumptions and cuts

Each entry gives the decision, why it was made, and what would change it.

## Platform
- **Android, not iOS.** The phone used for the demo is Android, and the dev Mac didn't have room for Xcode 26.4 (about 24 GB free). DAT supports both, with the same concepts.
- **minSdk 31 (Android 12).** This matches Meta's samples and gives the offline `SpeechRecognizer.createOnDeviceSpeechRecognizer`.

## SDK usage
- **DAT 1.1.0 instead of the "1.0" in the brief.** It's still the 1.x line, and pause/resume only exists from 1.1.0.
- **SDK isolation.** Only `:glasses` imports `com.meta.wearable.*`. The rest of the app talks to the `GlassesDevice` port in `:core`, so session logic and quality checks get JVM unit tests and can be reviewed without the SDK.
- **Raw YUV stream at MEDIUM (504×896) and 15 fps for live checks, with `capturePhoto()` for the evidence image.** The live frames give instant feedback for blur and darkness before the still is taken. The still is the image the extraction model sees.
- **Screen stays on during a walk-through.** Raw frames stop when the app is backgrounded. The alternative (a compressed stream plus an in-app HEVC decode) costs about a day. On a chest-mounted phone, keeping the screen on is acceptable. For real glasses, the compressed stream is noted in "with two more weeks".

## Session lifecycle (Phase 3)
- **Walk-through ≠ DAT session.** A walk-through (the job record's session) stays open across any number of DAT sessions. DAT sessions are terminal once STOPPED, so each drop ends one and recovery opens a new one with the same job and session IDs. The logic is a pure reducer in `:core` (`WalkthroughStateMachine`) with 21 unit tests.
- **Drop policy by cause.** Power or Bluetooth loss and folds reconnect automatically: the first retry comes at once when the link returns, with backoff of 1, 2, 4, 8, 16, then 30 s while it doesn't. **Tap-and-hold suspends** and waits for "resume". It may be deliberate, and fighting the wearer with automatic reconnects is worse than one spoken word.
- **After process death the camera never restarts by itself.** The unfinished walk-through is restored as suspended and announced. Turning a camera on without the wearer knowing is a privacy and trust problem.
- **Everything is spoken; nothing needs the screen.** Each transition has a short TTS line, written for someone in gloves in an attic. Messages queue rather than interrupt, so "disconnected" is never cut off by "reconnected".
- **The foreground service** keeps timers and (from Phase 4) the microphone alive with the screen off. Its notification has Pause, Resume and End.
- **The journal is append-only** (Room `session_events`). Pauses and disconnects in the job record are derived from it, never from in-memory state.

## Voice (Phase 4)
- **The parser doesn't depend on the speech engine** (`:core` `CommandParser`, about 80 tested phrasings). Commands must *start* the utterance, so conversation isn't mistaken for a command. Trade synonyms ("data plate") and common mishearings are accepted. Room and surface can come in any order.
- **A bare "stop" does nothing.** Ending needs "end walk-through". Ending a job by accident is costly; saying one extra word isn't.
- **Policy by state** (`CommandPolicy`):
  - Notes are accepted whenever the walk-through is open and not paused, even while the glasses reconnect.
  - **Photos are refused, never queued, without the camera**: a delayed photo would show the wrong thing.
  - When paused, only "resume" and "end" are accepted.
  - A capture with no room inherits the previous room, marked `room_inferred`.
- **The mic mutes while the app speaks**, so it can't obey its own prompts ("say resume to continue"). A tone acknowledges a capture command instantly, and the spoken confirmation follows once the file is saved.
- **The mic listens only when the app is on screen or a walk-through is open.** Unrecognised speech is counted, never stored. Recognised commands go into `voice_events` with their n-best alternatives, so command accuracy can be measured.
- **Evidence is written with temp-file + fsync + rename** before its database row exists. The capture ID is generated on the phone and is the upload idempotency key. A retake keeps the old photo and marks it `superseded_by`.

## Capture quality (Phase 5)
- **The metrics live in pure Kotlin `:core`** and run on luma downscaled to a 640 px long side, so a threshold means the same thing at any resolution. `quality-cli` runs the identical code on a laptop, so calibration measures what ships.
- **Checks:**
  - Laplacian-variance sharpness on the central 60% of the frame.
  - Mean luma and the crushed-shadow fraction (darkness).
  - Clipped-highlight fraction (glare; nameplates only, since a bright window behind a damaged wall is normal).
  - Global contrast (a flat or no-detail frame).
  - Border gradient energy and gradient centroid (a nameplate cut off or off-centre).
- **Only motion blur is retried automatically** (up to 3 shots after a 1.5 s hold-steady gate on live frames). Darkness, glare and framing need the technician, so they get a specific spoken instruction instead.
- **A photo that still fails is saved anyway**, flagged `RETAKE_SUGGESTED`. Throwing away the only photo of a damaged area is worse than keeping a soft one, and "retake" replaces it while keeping the original.
- **Thresholds are fitted, not guessed:** `eval/calibrate_quality.py` caps false retakes on usable frames at 10%, because a prompt that cries wolf gets ignored. They ship inside the APK from `config/`.

## Extraction and records (Phases 6–7)
- **One model call per capture, with a strict JSON schema** (structured outputs), and Pydantic validation of every response. Invalid output counts as a failure, never "fixed up".
- **The prompt prefers "illegible" to guessing.** A wrong serial on a claim is worse than a missing one; precision is reported separately from recall.
- **The model's confidence is the starting point, not the answer.** Validation rules lower it, and record why (`flags`):
  - Format checks, look-alike characters, missing evidence.
  - A model equal to the serial.
  - Implausible dates.
  - Serial-number date decoding (A.O. Smith YYWW, Bradford White letter codes; other brands are never guessed).
  - Area consistency, and no scale reference.
  - Image issues the model reported.
- **The record is rebuilt from the database on every request** and validated against the published JSON Schema before it leaves the server.
- **Estimation is deterministic rules** over observations, with a written rationale and source observation for every line. Quantities are `visual_estimate` (affected area plus a cut-back allowance, rounded up, with minimums) or `allowance`. Never "measured".

## Offline sync (Phase 8)
- **A capture is saved and queued in the same moment.** A persistent outbox in Room sends, in order, the job (session and journal), each capture, then "finalize". WorkManager runs passes when a network exists and wakes the app for retries.
- **Idempotency key = the phone-generated capture UUID plus SHA-256.** The server returns 200 "duplicate" for a repeat, and 409 for the same id with different bytes, so evidence is never overwritten.
- **Only an explicit "your data is wrong" (4xx) marks an item failed.** No network, 5xx, 429 and auth or URL misconfiguration are all retried with backoff (5 s doubling to 10 min, with jitter). Giving up would lose evidence.
- **Retakes don't cost extraction:** superseded photos are uploaded as evidence but not sent to the model.

## Assumptions
- One technician, one job, one pair of glasses per session.
- The back office runs on a laptop on the same Wi-Fi as the phone, or behind an HTTPS tunnel.

## Cut on purpose
- Multi-user auth and cloud deploy. They don't change what's being judged.
- On-device LLM. Accuracy matters more than offline extraction, and capture already works offline: extraction waits for signal.
- Display-glasses UI. Ray-Ban/Oakley Meta glasses have no display.
- A custom wake word. The platform doesn't allow one; "Hey Meta, start app" is experimental and can't be published.
- Editing extracted fields by hand in the app.
