# Try FieldCapture in 10 minutes

You need:
- An **Android 12+ phone** with a USB cable.
- A **Mac or Linux laptop** with Python 3.11+.
- Optionally an **Anthropic API key**. Without one, everything runs except reading the photos.

No Meta glasses are needed. The app uses Meta's **Mock Device Kit**, and the phone's back camera stands in for the glasses camera.

---

## 1. Install the app on the phone

If you received the zip, it includes a ready-built app: `release/FieldCapture.apk`.
If you downloaded the code from GitHub (folder `FIELD-CAPTURE-main`), there's no APK yet. Build it first, as in **Windows** below, or the README's Setup section on Mac/Linux.

**Option A, over USB (recommended):**
1. On the phone, open **Settings → About phone** and tap **Build number** 7 times to unlock Developer options. On Xiaomi phones, tap **MIUI/OS version** instead.
2. In **Settings → Developer options**, turn on **USB debugging**. On Xiaomi, also turn on **Install via USB** and **USB debugging (Security settings)**.
3. Plug the phone in and accept the **Allow USB debugging?** prompt on the phone.
4. On the laptop, install it:
```bash
adb install -r release/FieldCapture.apk
```
`adb` comes with Android platform-tools. On macOS: `brew install --cask android-platform-tools`.

**Option B, without a laptop:** copy `release/FieldCapture.apk` to the phone, open it in the Files app, and allow installing from that source.

## 2. Start the back office on the laptop

The back office receives uploads, runs extraction and builds the job record. You can capture without it; you need it to see records and estimates.

```bash
cd backend
```
```bash
python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
```
```bash
cp .env.example .env
```
Edit `backend/.env`:
- **With an API key:** set `ANTHROPIC_API_KEY=...`. You get real extraction with Claude.
- **Without a key:** set `FIELDCAPTURE_EXTRACTOR=fake`. The full pipeline runs, but photo fields come back empty ("not visible") because nothing reads the images.

Then start it:
```bash
.venv/bin/python -m fieldcapture_backend.api
```
Leave it running. It listens on port 8000.

## 3. Connect the phone to the back office

**Over USB (simplest):**
```bash
adb reverse tcp:8000 tcp:8000
```
The app's default address `http://127.0.0.1:8000` now reaches the laptop.

**Over Wi-Fi instead:**
1. Put the phone and laptop on the same network.
2. In the app, open the **Diagnostics** tab and set the URL to `http://<laptop-ip>:8000`. The token is `dev-token` unless you changed `FIELDCAPTURE_TOKEN`.
3. Tap **Save & test**.

## 4. Try a walk-through

1. **Open FieldCapture** and allow every permission it asks for: Bluetooth, camera, microphone, notifications.
2. **Device** tab: tap **Pair + wear**. The status should show *Glasses: Simulated Ray-Ban Meta · connected*.
3. **Session** tab: say **"start walk-through"**, or tap **Start walk-through** on Home. You'll hear *"Glasses connected. Ready to capture."* and see the live camera preview.
4. Point the back camera and speak:

| Say | What happens |
|---|---|
| **"capture nameplate"** | Beep, photo, quality check, "Nameplate captured." |
| **"capture damage, kitchen, north wall"** | Damage photo, tagged with the room and surface |
| **"capture damage ceiling"** | Room carried over: "…still in kitchen" |
| **"note: subfloor soft by the cabinet"** | Voice note saved (no camera needed) |
| **"retake"** | Replaces the last photo (the old one is kept as evidence) |
| **"pause"** / **"resume"** | Pauses or resumes capture |
| **"end walk-through"** | Ends the job, uploads, and the back office builds the record |

5. **Home** → tap the finished walk-through → **Observations**, **Estimate** and **Record** tabs. Give the back office a few seconds and tap **Refresh** if extraction is still running.

**Testing without speaking:** the **Device** tab has a **Type a voice command** box that goes through the same path as speech.

## 5. Try the failure handling

- **Bad photo:** cover the camera or point it into a dark cupboard and say "capture nameplate". You'll hear a specific fix ("Lighting is insufficient…").
- **Glasses disconnect:** during a walk-through, tap **Device → Power off**. The app says it's reconnecting; notes still work, photos are refused. Then tap **Power on → Unfold → Don**: it reconnects into the same walk-through.
- **No signal:** turn on airplane mode, capture something, and the **Captures** tab shows *waiting to upload*. Turn airplane mode off and it syncs. Nothing is lost.
- **Tap on the glasses:** the Device tab's **Tap** button simulates the glasses touchpad: one tap pauses, another resumes.

---

## Windows (PowerShell)
Full Windows + VS Code guide, from installing the tools to running the tests: [docs/windows_vscode.md](docs/windows_vscode.md). The short version:

`.sh` scripts don't run in PowerShell. Use these instead, from the project folder.

**Build the APK (only if there's no `release\FieldCapture.apk`):**
1. Install **Android Studio**, then open the `android` folder with **File → Open**. It downloads the SDK and creates `android\local.properties`. Let the first Gradle sync finish.
2. Build:
```powershell
cd android
```
```powershell
.\gradlew.bat :app:assembleDebug
```
The APK lands in `android\app\build\outputs\apk\debug\app-debug.apk`. Install it with:
```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```
`adb.exe` is in `%LOCALAPPDATA%\Android\Sdk\platform-tools`. Alternatively, with the phone plugged in, click **Run ▶** in Android Studio, which builds and installs in one step.

**Back office:**
```powershell
cd backend
```
```powershell
python -m venv .venv
```
```powershell
.venv\Scripts\pip install -r requirements.txt
```
```powershell
copy .env.example .env
```
Edit `backend\.env` as described above, then start it:
```powershell
.venv\Scripts\python -m fieldcapture_backend.api
```
Windows Firewall may ask about Python: allow it on **Private networks** if the phone connects over Wi-Fi.

**Connect the phone:** `adb reverse tcp:8000 tcp:8000`, the same as on Mac.

**Make the zip on Windows:**
```powershell
powershell -ExecutionPolicy Bypass -File scripts\make_zip.ps1
```

## Troubleshooting
| Problem | Fix |
|---|---|
| `INSTALL_FAILED_USER_RESTRICTED` (Xiaomi) | Turn on **Install via USB**, keep the phone unlocked, and tap **Install** on the prompt. Retry if it times out. |
| "Voice unavailable" or nothing is heard | Check the microphone permission. On some phones voice needs internet until offline English is installed: **Settings → Google → Voice → Offline speech recognition**. Use the typed-command box meanwhile. |
| Start button greyed out | Pair the mock glasses first (**Device → Pair + wear**). |
| Record says "Not synced yet" | Check the back office is running, then run `adb reverse tcp:8000 tcp:8000` again (it resets when the cable is replugged). Use **Diagnostics → Save & test** to check. |
| Black preview | The back camera is covered or facing a surface. |

To build from source instead of using the prebuilt APK, see the **Setup** section of `README.md`.
