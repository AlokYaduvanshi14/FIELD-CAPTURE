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
(to fill in from `MockGlassesConnectivityTest` and manual runs)
| Measurement | Value | How |
|---|---|---|
| Raw frame buffer size at MEDIUM | – | first-frame log line |
| Session start → STREAMING (mock) | – | connectivity test |
| powerOff → STOPPED reason | – | `powerOffMidStreamIsReportedAsDeviceLost` |
| capturePhoto latency (mock) | – | Device screen |
