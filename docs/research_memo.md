# Research memo: Meta glasses for field estimation

*One page. Numbers marked ⏳ come from the evaluation run and are filled in from `eval/reports/`, never estimated.*

## What today's glasses can do for estimating
- **Hands-free evidence capture works.** The camera is at eye level, so it sees what the technician sees. A voice command is faster than taking out a phone, and the wearer's hands stay on the ladder. DAT exposes a camera stream (at most 720×1280, 2–30 fps) and in-stream stills. The whole loop runs on DAT 1.1.0 without touching the phone: voice → photo → quality check → saved → uploaded → job record.
- **Session control from the frame is usable.** A cap-touch tap pauses and resumes, and tap-and-hold ends the session. That's enough for "stop recording, the homeowner is talking".

## What they can't do (yet)
- **Read small print reliably.** The stream tops out at 720×1280. Bandwidth pressure lowers resolution first, then fps (the docs say never below 15 fps), and frames are HEVC-compressed over Bluetooth. A stamped serial number 3 mm tall at arm's length is a handful of pixels. ⏳ Accuracy on the same nameplates, full phone photo vs. the glasses-simulated variant: serial number ⏳ vs ⏳, model ⏳ vs ⏳. Mock Device Kit's own phone-camera photos were 480×640, which is useless for this.
- **See in the dark.** There is no light. ⏳ Low-light frames passing the on-device check: ⏳/⏳. Attics, crawlspaces and under-sink cabinets are the main working environment, not an edge case.
- **Measure size.** There's no depth sensor. Area comes from reference objects (outlet plates, doors) and is labelled a visual estimate. ⏳ MAPE against a tape measure: ⏳%.
- **Hear the wearer through the SDK, in production.** The glasses mic reaches the phone as a Bluetooth HFP headset, outside DAT. DAT's in-band audio and on-glasses ASR are experimental, can't be published, and the ASR is documented to stop after about a minute. Voice therefore runs on the phone's recognizer. On my test phone that needed signal, because no offline English model was installed, which is a real risk in an attic.
- **Know when an app is allowed to be heard.** There's no custom wake word ("Hey Meta, start app" is experimental). An app that wants hands-free commands has to keep the phone recognizer running, which is a battery and privacy cost.

## What I found that the docs leave out
All measured on DAT 1.1.0 with Mock Device Kit on a Redmi 10 (Android 13). Details are in `docs/sdk_findings.md`.
1. **A session can die without saying so.** Powering the glasses off about 20 ms after a photo transfer closed the device channels, but `DeviceSession` never reached STOPPED: the app would have shown "streaming" forever. I added a watchdog: if the link has been down 3 s and the session isn't stopped, stop it and report a drop. Recovery then took about 0.3 s once the glasses came back.
2. **Folding looks exactly like tap-and-hold.** Both stop the session with "Session ended by device", and no `HINGE_CLOSED` stream error arrived, although the 1.1.0 changelog says it should. Only the device metadata's `hingeState` tells them apart. That matters: a fold should auto-reconnect, while a deliberate tap-and-hold should not.
3. **`resume()` is silently dropped if it's sent before PAUSED is confirmed.** A quick "pause… resume" got stuck until the call was re-issued.
4. **The raw frame layout isn't documented** ("decoded YUV"). It turned out to be unpadded 4:2:0, `w×h×1.5` bytes. Raw frames also stop when the app is backgrounded (compressed ones don't), so a hands-free app doing on-phone image analysis has to keep the screen on or decode HEVC itself.
5. **Mock Device Kit ignores the requested resolution and fps** for both feed types. A file feed came through at its own 540×960; the phone camera at 480×640 and 30 fps instead of the 504×896 at 15 fps requested. Thresholds tuned on mock frames would be wrong on real glasses.
6. **Developer Mode registration:** DAT logs "Failed to read metadata from manifest" for the documented `0`/`0` IDs, whether given as a literal or as a string resource. MDK doesn't care. I couldn't verify real-glasses registration.
7. **Tooling:** on Android 13, `SpeechRecognizer.triggerModelDownload()` after `LANGUAGE_UNAVAILABLE` crashes the process inside the framework, where it can't be caught.

## The first hardware change I'd make
**A forward-facing work light, switched on with a voice command, before any resolution or depth upgrade.**

**Evidence:**
- ⏳ Of the labelled frames, ⏳% were low-light and ⏳% of those failed the brightness check.
- Extraction accuracy on low-light nameplates was ⏳% against ⏳% in normal light.
- Darkness is the one failure the technician can't fix by holding still or stepping back, and it's the commonest condition in the places water damage hides.
- A 1–2 W LED needs no new data path: it's a GPIO toggle the glasses firmware could expose like the capture button.

**Second change:** a higher-resolution still mode reachable from DAT without the experimental flag. Serial numbers are the field estimators need most and the one most limited by pixels (⏳ serial accuracy, phone vs glasses-simulated). A ToF ranger for true size would come third. It's the most expensive change, and size only drives line-item quantities, which an estimator checks on site anyway.

## What I'd ask Meta's developer team
1. Is the session-never-stops case (finding 1) a Mock Device Kit artefact, or can real glasses lose the link without a terminal state?
2. Which stop paths emit `HINGE_CLOSED` on real glasses?
3. When will `Camera.photo` (full resolution) and HFP-quality speech be publishable?
4. What exactly is the stream resolution under typical Bluetooth congestion?
