#!/usr/bin/env bash
# Check the shared toolchain declared in dev/build/toolchain.json.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
. "$ROOT/dev/build/env.sh"
exec python3 -B "$ROOT/dev/build/toolchain.py" check
