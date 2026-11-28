# Running FieldCapture on Windows with VS Code

The project has two parts, and both run from one VS Code window:

| Part | Language | What it does | Runs on |
|---|---|---|---|
| `backend/` | Python | back office: extraction, estimate, job record | your PC (port 8000) |
| `android/` | Kotlin (Gradle) | the app: voice, mock glasses, capture, offline sync | your Android 12+ phone |

VS Code edits, builds and tests both. The app itself runs on a real phone over USB. Android emulators have no back camera for the mock glasses, so the phone is the target.

---

## 1. Install once (about 15 minutes)

| Tool | How | Check in a new PowerShell |
|---|---|---|
| **Git** | https://git-scm.com/download/win | `git --version` |
| **Python 3.11+** | https://www.python.org/downloads/; tick **"Add python.exe to PATH"** | `python --version` |
| **JDK 17 or 21** | https://adoptium.net (Temurin); tick **"Set JAVA_HOME"** | `java -version` |
| **Android SDK** | Option A or B below | `adb version` |
| **VS Code** | https://code.visualstudio.com | |

**Android SDK, option A (easiest): Android Studio.**
1. Install Android Studio and open it once. It downloads the SDK to `%LOCALAPPDATA%\Android\Sdk`.
2. In **SDK Manager**, tick **Android 16 (API 36)** and **SDK Platform-Tools**.
3. You never have to use Android Studio again after this.

**Android SDK, option B (no Android Studio): command-line tools.**
1. Download "Command line tools only" from https://developer.android.com/studio#command-line-tools-only.
2. Extract it to `C:\Android\cmdline-tools\latest`, so that `C:\Android\cmdline-tools\latest\bin\sdkmanager.bat` exists.
3. Install the SDK packages in PowerShell:
```powershell
C:\Android\cmdline-tools\latest\bin\sdkmanager.bat --sdk_root=C:\Android "platform-tools" "platforms;android-36" "build-tools;36.0.0"
```
```powershell
C:\Android\cmdline-tools\latest\bin\sdkmanager.bat --sdk_root=C:\Android --licenses
```

**Environment variables** (Start → "Edit the system environment variables" → Environment Variables):
- `ANDROID_HOME` = `C:\Users\<you>\AppData\Local\Android\Sdk` (option A) or `C:\Android` (option B).
- Add `%ANDROID_HOME%\platform-tools` to **Path**, so `adb` works everywhere.
- Close and reopen VS Code afterwards. It only picks up variables at start-up.

**Phone USB driver:** most phones work out of the box. If `adb devices` shows nothing, install the phone maker's USB driver, or Google's (in Android Studio: SDK Manager → SDK Tools → Google USB Driver).

---

## 2. Open the project in VS Code
1. **File → Open Folder…** and choose the project root, the folder containing `README.md`, `android\` and `backend\`.
2. Accept **Install recommended extensions** (Python, Gradle, Kotlin, YAML).
3. Point Gradle at the SDK. Create `android\local.properties` with one line, using double backslashes:
```
sdk.dir=C\:\\Users\\<you>\\AppData\\Local\\Android\\Sdk
```
   This step is optional if `ANDROID_HOME` is set.

The project ships ready-made tasks. Open them with **Terminal → Run Task…**:

| Task | What it runs |
|---|---|
| Backend: install | creates `backend\.venv` and installs the requirements |
| Backend: run | starts the back office on port 8000 |
| Backend: tests | 31 pytest tests |
| Android: core unit tests | 57 Kotlin tests, no phone needed |
| Android: build APK | `gradlew.bat :app:assembleDebug` |
| Android: install on phone + connect to backend | `adb install` + `adb reverse tcp:8000 tcp:8000` |
| Android: on-device tests | 15 instrumented tests on the phone |
| Eval: check labels | validates `eval\dataset\labels.csv` |

The same commands are shown below if you'd rather type them in the terminal (**Terminal → New Terminal**, PowerShell).

---

## 3. Backend (Python)
```powershell
cd backend
```
```powershell
python -m venv .venv
```
```powershell
.venv\Scripts\python -m pip install -r requirements.txt
```
```powershell
copy .env.example .env
```
Open `backend\.env` in VS Code and set:
- `ANTHROPIC_API_KEY=...` for real extraction, **or**
- `FIELDCAPTURE_EXTRACTOR=fake` to run without a key (photo fields come back empty).

Then run it:
```powershell
.venv\Scripts\python -m fieldcapture_backend.api
```
Leave this terminal running. Check it by opening http://127.0.0.1:8000/healthz in a browser.

- **Debug with breakpoints:** **Run and Debug** (Ctrl+Shift+D) → **Back office (debug)** → ▶.
- **Interpreter:** press Ctrl+Shift+P → **Python: Select Interpreter**, and choose `backend\.venv\Scripts\python.exe`. After that the **Testing** panel (flask icon) runs the backend tests.
- **Windows Firewall:** if it asks about Python, allow **Private networks**. That's only needed when the phone connects over Wi-Fi.

`.venv\Scripts\python` is called directly, so you never need `Activate.ps1`, and PowerShell's script-execution policy doesn't matter.

---

## 4. Android app (Kotlin)
Open a **second** terminal (the **+** in the terminal panel):
```powershell
cd android
```
```powershell
.\gradlew.bat :core:test
```
```powershell
.\gradlew.bat :app:assembleDebug
```
The first run downloads Gradle and the libraries, which takes 5–10 minutes. Later runs take seconds.

**Prepare the phone:**
1. **Settings → About phone →** tap **Build number** 7 times. On Xiaomi, tap **MIUI version**; on Samsung, it's under Software information.
2. In **Developer options**, turn on **USB debugging**. On Xiaomi, also turn on **Install via USB** and **USB debugging (Security settings)**.
3. Plug in the phone and accept **Allow USB debugging?**. Then check it's visible:
```powershell
adb devices
```

**Install and connect to the back office:**
```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```
```powershell
adb reverse tcp:8000 tcp:8000
```
Run `adb reverse` again whenever you replug the cable. Over Wi-Fi instead, find the PC's address with `ipconfig` (IPv4 Address) and enter `http://<that-ip>:8000` on the app's **Diagnostics** tab.

**On-device tests** (back office running, phone plugged in):
```powershell
.\gradlew.bat :app:connectedDebugAndroidTest
```

---

## 5. Use the app
1. Open **FieldCapture** on the phone and allow every permission.
2. On the **Device** tab, tap **Pair + wear**. The phone's back camera now acts as the glasses camera.
3. Say **"start walk-through"**, then **"capture nameplate"**, **"capture damage, kitchen, north wall"**, **"note: subfloor soft by the cabinet"**, and finally **"end walk-through"**.
4. On **Home**, tap the walk-through to see the **Observations**, **Estimate** and **Record** tabs.

Failure demos and more commands are in `TRY_IT.md` §4–5.

---

## 6. Evaluation (once photos are labelled)
```powershell
backend\.venv\Scripts\python eval\run_eval.py --dry-run
```
```powershell
backend\.venv\Scripts\python eval\calibrate_quality.py
```
```powershell
backend\.venv\Scripts\python eval\run_eval.py
```
In order: check the labels, fit the quality thresholds, then run the extraction eval.

## 7. Package a zip for someone else
```powershell
powershell -ExecutionPolicy Bypass -File scripts\make_zip.ps1
```

---

## Troubleshooting
| Symptom | Fix |
|---|---|
| `./scripts/make_zip.sh` does nothing | That's a bash script. On Windows, use `scripts\make_zip.ps1`. |
| `SDK location not found` | Set `ANDROID_HOME`, or create `android\local.properties` as in §2, then restart VS Code. |
| `JAVA_HOME is not set` / wrong Java | Install JDK 17 or 21 with "Set JAVA_HOME", then restart VS Code. Check with `java -version`. |
| `'python' is not recognized` | Reinstall Python with "Add to PATH", or use `py -3` instead of `python`. |
| `adb devices` is empty | Use a data cable, not charge-only. Pick **File transfer** in the phone's USB notification, accept the debugging prompt, and install the USB driver. |
| `INSTALL_FAILED_USER_RESTRICTED` (Xiaomi) | Turn on **Install via USB**, keep the phone unlocked, and tap **Install** on the prompt. Retry if it times out. |
| App says the record is "Not synced yet" | Make sure the back office terminal is still running, then run `adb reverse tcp:8000 tcp:8000` again. |
| Gradle is very slow the first time | Normal: it's downloading dependencies. Windows Defender scanning `%USERPROFILE%\.gradle` slows it further; you can add that folder to Defender's exclusions. |
