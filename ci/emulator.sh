#!/usr/bin/env bash
set -euo pipefail
python3 ci/smoke.py
mv "$RUNNER_TEMP/cam-preview.apk" app/build/outputs/apk/smoke/app-smoke.apk
python3 ci/smoke.py preview
