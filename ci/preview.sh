#!/usr/bin/env bash
set -euo pipefail
mv app/build/outputs/apk/smoke/app-smoke.apk "$RUNNER_TEMP/cam-smoke.apk"
bash ./gradlew --no-daemon assembleSmoke -PdemoScreens=true
mv app/build/outputs/apk/smoke/app-smoke.apk "$RUNNER_TEMP/cam-preview.apk"
mv "$RUNNER_TEMP/cam-smoke.apk" app/build/outputs/apk/smoke/app-smoke.apk
