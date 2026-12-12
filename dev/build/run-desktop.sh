#!/usr/bin/env bash
# Start the desktop host from source on a private profile and a free port.
# Nothing here touches the real data/config folders or the beta port 8781.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
cd "$ROOT"
. dev/build/env.sh

platform=wsl
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) platform=windows ;;
esac

wait_for_release_lock() {
  local lock=/mnt/c/Users/mindtravel/source/Reduction/.git/reduction-release.lock
  [ -e "$lock" ] || return 0
  while ! flock -n "$lock" true; do
    echo "release running; sleeping 120s" >&2
    sleep 120
  done
}

free_port() {
  "${PYTHON:-python3}" - <<'PY'
import socket
while True:
    socket_ = socket.socket()
    socket_.bind(("127.0.0.1", 0))
    port = socket_.getsockname()[1]
    socket_.close()
    if port not in (8780, 8781):
        print(port)
        break
PY
}

profile=$(mktemp -d "${TMPDIR:-/tmp}/reduction-desktop-XXXXXX") || exit 1
data="$profile/data"
config="$profile/config"
tools="$profile/tools"
mkdir -p "$data" "$config" "$tools"
port=$(free_port)

grouped=0
cleanup() {
  if [ -n "${pid:-}" ]; then
    if [ "$grouped" = 1 ]; then
      kill -- -"$pid" 2>/dev/null || true
    else
      kill "$pid" 2>/dev/null || true
    fi
    wait "$pid" 2>/dev/null || true
  fi
  rm -rf -- "$profile"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

export REDUCTION_DATA_DIR="$data"
export REDUCTION_CONFIG_DIR="$config"
export REDUCTION_TOOLS_DIR="$tools"
export REDUCTION_ROOT="$ROOT"

gradle_bin=${GRADLE:-$ROOT/gradlew}
serial=${REDUCTION_SERIAL_GRADLE:-$HOME/reduction-tasks/.bin/gradlew-serial}
if [ -x "$serial" ]; then
  gradle_cmd=("$serial" "$gradle_bin")
else
  gradle_cmd=("$gradle_bin")
fi

echo "Reduction desktop from source: http://localhost:$port"
echo "profile: $profile"
if [ "$platform" = windows ]; then
  echo "Starting the native Windows host and its backend."
else
  echo "Starting the WSL backend host (no Windows shell). Open the URL in a browser."
fi
echo "Press Ctrl-C to stop."

wait_for_release_lock
if command -v setsid >/dev/null 2>&1; then
  grouped=1
  setsid "${gradle_cmd[@]}" --no-daemon --console=plain ":platform:$platform:run" --args="$port" &
else
  "${gradle_cmd[@]}" --no-daemon --console=plain ":platform:$platform:run" --args="$port" &
fi
pid=$!
wait "$pid"
