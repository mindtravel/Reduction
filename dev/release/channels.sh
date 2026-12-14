#!/usr/bin/env bash
# Run on the WSL release host; the internal worker receives only build settings.
set -euo pipefail
. "$(dirname "$0")/../build/env.sh"
cd "$ROOT"
export GRADLE
case "${1:-status}" in
  internal|quick|quick-check|quick-gate|status)
    unset REDUCTION_ANDROID_KEYSTORE_PROPERTIES REDUCTION_ANDROID_CERT_SHA256
    ;;
  prepare)
    export REDUCTION_ANDROID_CERT_SHA256
    export REDUCTION_ANDROID_KEYSTORE_PROPERTIES="${REDUCTION_ANDROID_KEYSTORE_PROPERTIES:-$ROOT/dev/local/keystore.properties}"
    ;;
esac
umask 077
exec python3 -B "$ROOT/dev/release/channels.py" "$@"
