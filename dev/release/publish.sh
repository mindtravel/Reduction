#!/usr/bin/env bash
# Private Android preparation and legacy read-back. Public promotion is approved by the two-platform publisher.
set -euo pipefail
. "$(dirname "$0")/../build/env.sh"
cd "$ROOT"
export ROOT GRADLE REDUCTION_UPDATE_HOST REDUCTION_UPDATE_DIR REDUCTION_UPDATE_MANIFEST
export REDUCTION_UPDATE_WINDOWS_INTERFACE REDUCTION_UPDATE_WINDOWS_BIN REDUCTION_UPDATE_HTTPS_ORIGIN_IP
export REDUCTION_ANDROID_RELEASE_STATE REDUCTION_ANDROID_CERT_SHA256 REDUCTION_UPDATE_VERIFY_PUBLIC
exec python3 "$ROOT/dev/release/android_publish.py" "$@"
