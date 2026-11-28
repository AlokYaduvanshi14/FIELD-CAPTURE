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

## Assumptions
- One technician, one job, one pair of glasses per session.
- The back office runs on a laptop on the same Wi-Fi as the phone, or behind an HTTPS tunnel.

## Cut on purpose
- Multi-user auth and cloud deploy. They don't change what's being judged.
- On-device LLM. Accuracy matters more than offline extraction, and capture already works offline: extraction waits for signal.
- Display-glasses UI. Ray-Ban/Oakley Meta glasses have no display.
- A custom wake word. The platform doesn't allow one; "Hey Meta, start app" is experimental and can't be published.
- Editing extracted fields by hand in the app.
