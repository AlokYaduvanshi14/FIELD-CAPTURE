#!/usr/bin/env bash
# Builds the app and packs the repo + prebuilt APK into dist/FieldCapture.zip for reviewers.
# Excludes build outputs, virtualenvs, local secrets and machine-specific files.
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$(pwd)

(cd android && ./gradlew -q :app:assembleDebug)
mkdir -p release dist
cp android/app/build/outputs/apk/debug/app-debug.apk release/FieldCapture.apk

rm -f dist/FieldCapture.zip
zip -qr dist/FieldCapture.zip . \
  -x ".git/*" "dist/*" "*/build/*" "*/.gradle/*" "android/.kotlin/*" "*/.venv/*" \
     "backend/.env" "backend/data/*" "android/local.properties" "*/__pycache__/*" \
     "*/.pytest_cache/*" "*.DS_Store" ".idea/*"
echo "wrote $ROOT/dist/FieldCapture.zip ($(du -h dist/FieldCapture.zip | cut -f1)); start with TRY_IT.md"
