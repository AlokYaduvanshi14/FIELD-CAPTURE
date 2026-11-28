# FieldCapture: hands-free field capture on AI glasses

An Android app on Meta's Wearables Device Access Toolkit (DAT) 1.1.0. It turns a technician's spoken walk-through into a structured job record with draft estimate line items. It is developed against **Mock Device Kit**: no glasses are required.

> Work in progress. This README is finished in the last phase. See `docs/` for current notes.

## Status
| Phase | State |
|---|---|
| 2 Project setup, DAT + Mock Device Kit, first frames | ✅ verified on device |
| 3 Session lifecycle, disconnect recovery, journal, foreground service | ✅ 21 unit + 8 on-device tests |
| 4 Voice commands (parser, policy, continuous speech, captures saved locally) | ✅ 39 unit + 10 on-device tests |
| 5–10 | not started |

## Repository layout
```
android/   Gradle project: core (pure Kotlin), glasses (DAT adapter), app (Compose UI)
backend/   FastAPI back office: extraction, estimation, job records (later phase)
eval/      dataset, labels, evaluation scripts (later phase)
docs/      decisions.md, sdk_findings.md, capture_shot_list.md
```

## Build (so far)
Requirements: JDK 17+, the Android SDK (platform 36), and an Android 12+ phone with USB debugging on.
```bash
cd android
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties
./gradlew :core:test                      # JVM unit tests, no device needed
./gradlew :app:installDebug               # install on the phone
./gradlew :app:connectedDebugAndroidTest  # Mock Device Kit integration tests on the phone
```

## AI tools used
Claude Code (Claude Opus 5.5) for planning, SDK research and code generation, checked against Meta's Android samples and API reference. Details are recorded per phase in the commit history.
