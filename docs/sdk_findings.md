# DAT SDK findings (working notes for the research memo)

Every fact here was checked against the DAT 1.1.0 Android artifacts (they compile in this repo), the official samples at github.com/meta/meta-wearables-dat-android (CameraAccess, BirdSpotter), or wearables.developer.meta.com. **Unverified** marks anything that hasn't been confirmed on a device yet.

## Version and setup
- Current DAT is **1.1.0** (2026-11-20). 1.0.0 shipped 2026-09-24. The brief says "DAT 1.0". We use 1.1.0 because `DeviceSession.pause()/resume()` first appear there, and pause/resume is a core requirement.
- Maven Central, `com.meta.wearable:mwdat-{core,camera,mockdevice}:1.1.0`. No token or extra repository is needed.
- The samples use AGP 8.11.1, Kotlin 2.2.21, compileSdk 36, minSdk 31. We kept those versions.
- Registration meta-data: `com.meta.wearable.mwdat.APPLICATION_ID` and `CLIENT_TOKEN`. Developer Mode uses `0`/`0`. A callback URL scheme intent-filter is also required.

## Docs vs. reality (what the docs leave out)
1. **Raw frame pixel layout is undocumented.** The API reference for `VideoFrame` says only "decoded YUV pixel data". It doesn't say I420, NV12 or NV21, or what the stride is. We read only the leading width×height Y plane, which is correct for every YUV 4:2:0 layout. At the first frame we log the buffer size so the layout can be inferred on a device (**unverified** until the first run).
2. **Raw streams stop in the background; compressed streams keep going.** Source: a BirdSpotter sample comment. It isn't stated in the Android API docs. The practical result is that a hands-free app doing on-phone image analysis must keep the screen on, or decode HEVC itself.
3. **Mock Device Kit and `capturePhoto`.** A phone-camera feed takes precedence over `setCapturedImage`. Source: route descriptions in the MockDevice MCP. So in the demo, mock "photos" are real phone-camera frames, not a canned image.
4. **No way to tell why a session stopped.** The session only reports `STOPPED`. The cause has to be pieced together from the last `StreamError` (HINGE_CLOSED, THERMAL_HOT, BATTERY_LOW, PEAK_POWER_LIMIT), from link state, or from our own stop() call. A tap-and-hold on the glasses can't be told apart from another experience taking the camera.
5. **STOPPED is terminal.** Recovering from a drop means creating a new session and attaching the camera again. Unfolding the glasses restores Bluetooth but doesn't restart anything.
6. **Mock video must be HEVC** on Android, which doesn't transcode. H.264 is rejected when the stream starts.
7. **There's no audio path in the mock.** MDK can't inject PCM. The glasses mic reaches phones over Bluetooth HFP, outside DAT, and SDK audio streaming is experimental. So voice uses the phone mic.

## Capabilities that matter for field capture
- Stream sizes are 720×1280, 504×896 and 360×640 (portrait) at 2/7/15/24/30 fps. Bandwidth pressure lowers resolution first, then fps, and the docs say fps "never below 15".
- `Stream.capturePhoto()` returns `PhotoData.Bitmap` or `PhotoData.HEIC`. Only one capture can be in flight at a time. HEIC orientation is stored in EXIF.
- Standalone `Camera.photo` (up to 4032×3024) is experimental and can't be published.
- With MDK we can simulate power, fold, don/doff, cap-touch tap (pause/resume) and tap-and-hold (stop), plus battery, thermal and update-required states.

## Measured on device
Device: Redmi 10 (220333QBI), Android 13 / API 33, DAT 1.1.0, Mock Device Kit. Run on 2026-11-28: `MockGlassesConnectivityTest` passed 3/3 (stream + photo + stop, power-off drop, cap-touch pause/resume).

| Measurement | Value | How |
|---|---|---|
| Raw frame size with an HEVC file feed, MEDIUM requested | **540×960** (the file's size, **not** 504×896) | first-frame log line |
| Raw buffer size | 777,600 bytes = 540×960×1.5, i.e. YUV 4:2:0 with no row padding | same |
| powerOff mid-stream | session error "Session ended by device", then STOPPED ~30 ms later; classified DEVICE_LOST | logcat + test |
| Cap-touch tap | STREAMING → PAUSED → STREAMING (two taps) | test |
| Raw frames with the **phone back camera** as feed, MEDIUM / 15 fps requested | **480×640 at ~30 fps** (145–150 frames per 5 s); buffer 460,800 B = 480×640×1.5 | frame-stats log, 2026-11-28 13:33–13:35 |
| capturePhoto, phone-camera feed | **480×640 JPEG, 1,020–1,367 ms** over 9 captures; 60–102 KB for normal scenes, 2 KB for a black frame | Device screen event log |
| Compressed frames received with `compressVideo=false` | 0 | frame-stats log |

**Finding:** with the phone-camera feed, MDK ignores both the requested size and the requested fps (480×640 at 30 fps instead of 504×896 at 15), and in-stream photos are only 480×640. That's too low to judge nameplate legibility from mock captures. So the eval measures extraction on the user's own full-resolution photos, scaled down to the real glasses' stream and photo sizes, and the demo's mock captures are treated as a pipeline check, not an accuracy check.

**Debugging note:** an earlier manual run showed a blank preview, and the old build only logged the first frame when the preview was subscribed. Frame counters (received / compressed / unreadable / delivered, every 5 s) now make that case visible. In the re-run, frames flowed from the first second.

**Finding:** MDK doesn't apply the requested `VideoQuality` to a file feed; it streams at the source resolution. Real glasses scale to the requested size. Quality thresholds must therefore be fitted on frames normalized to a fixed size (we use a long side of 1280 for stills), not on whatever the mock emits.

### Phase 3: lifecycle behaviour measured on device
`WalkthroughRecoveryTest` + `MockGlassesConnectivityTest`: **8/8 pass** on the Redmi 10 (2026-11-28 13:58).

| Event (Mock Device Kit) | What DAT reports | Time to classify | Our handling |
|---|---|---|---|
| `powerOff()` | session error "Session ended by device" or "DAT Wearables App on the glasses is not reachable", then STOPPED; link goes down | ~30 ms | DEVICE_LOST → reconnect with backoff, same walk-through |
| `fold()` | "Session ended by device", STOPPED, **no `HINGE_CLOSED` stream error, link stays up**; `Device.hingeState` = CLOSED | ~6 ms | HINGE_CLOSED (from hinge state) → "put them back on" → reconnect on unfold |
| captouch `tapAndHold()` | "Session ended by device", STOPPED, link up, hinge open | 1.5 s (settle window expires) | ENDED_ON_GLASSES → suspended, waits for "resume" |
| `pause()` then `resume()` 4 ms later | resume() silently ignored (session not yet PAUSED), then PAUSED arrives | – | re-issue resume() when the late PAUSED lands |
| New session after a drop → STREAMING | | 85–300 ms | |

**Findings:**
- **A fold is indistinguishable from a tap-and-hold** in the session/stream callbacks. Only the device metadata's `hingeState` separates them. The 1.1.0 changelog says folding now emits `StreamError.HINGE_CLOSED`, but on MDK it didn't arrive before STOPPED.
- **`resume()` before the PAUSED confirmation is dropped without an error.** Any voice "pause … resume" sequence has to wait for the confirmation or re-issue the call. The state machine re-issues it.
- **Tap-and-hold costs 1.5 s to classify**, because "nothing else happened" can only be inferred by waiting out the settle window. That's acceptable, since it means the wearer deliberately stopped.

### Phase 4: voice
- **Audio path:** voice uses the phone microphone and Android `SpeechRecognizer`. MDK can't inject audio, the glasses mic reaches phones over Bluetooth HFP (outside DAT), and DAT's audio streaming and on-glasses ASR (`mwdat-speech`) are experimental and can't be published.
- **Redmi 10 / Android 13:** `isOnDeviceRecognitionAvailable()` returns true, but the first session fails with `LANGUAGE_UNAVAILABLE`, because no offline en-US model is installed. The app falls back to the default (network) recognizer and shows a hint. **In an attic with no signal, voice commands only work once offline English is installed.** That's a real field risk, and it goes in the memo.
- **`SpeechRecognizer.triggerModelDownload()` crashes the process** with an NPE inside the framework's Handler when it's called after `LANGUAGE_UNAVAILABLE`, even if the recognizer is kept alive. It can't be caught, so it was removed.
- **Command → saved evidence (MDK, file feed):** a capture photo was saved 71–131 ms after the command (`VoiceCaptureTest`, 2026-11-28). Speech recognition latency isn't included here; it gets measured in the manual run.
- **Open issue:** DAT logs `Failed to read metadata from manifest: com.meta.wearable.mwdat.APPLICATION_ID` with the Developer Mode value `0`, whether it's given as a literal (stored as an Integer in the meta-data Bundle) or as a string resource. MDK registration works regardless. This needs checking on real glasses.

**Tooling finding (Xiaomi/MIUI):** `adb install` fails with `INSTALL_FAILED_USER_RESTRICTED` even with "Install via USB" on, so APKs are pushed and installed by hand. `am instrument` and `pm grant` still work over adb.
