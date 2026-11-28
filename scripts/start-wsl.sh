#!/usr/bin/env bash
# Start the desktop backend on WSL or Linux. An optional port selects the listener.
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/../dev/build/env.sh"
cd "$ROOT"
$GRADLE -q :platform:windows:installDist
if [ "${1:-8780}" = 8780 ]; then
  exec platform/windows/start.sh restart
fi
export REDUCTION_AGENT_SYSTEMD=1
export REDUCTION_ROOT="$ROOT"
exec platform/windows/build/install/reduction/bin/reduction "$@"
