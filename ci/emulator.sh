#!/usr/bin/env bash
set -euo pipefail
# $1 is the half to drive: main (sign-in and the upload flow) or history (the rest).
if [[ "$1" == main ]]; then
  python3 ci/smoke.py
  python3 ci/smoke.py preview
else
  python3 ci/smoke.py history
fi
