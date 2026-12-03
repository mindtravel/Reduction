#!/usr/bin/env bash
# Verify the installed JVM against a fresh library and keep each run's outputs separate.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../../.." && pwd)"
HERE="$ROOT/docs/plugin/prompt/versions/verify"
cd "$ROOT"
. "$ROOT/dev/build/env.sh"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/reduction-verify-XXXXXX")"
OUT="$(mktemp -d "${REDUCTION_VERIFY_EVIDENCE_PARENT:-${TMPDIR:-/tmp}}/reduction-source-copy-XXXXXX")"
SERVER_PID=""
cleanup() {
  if [ -n "$SERVER_PID" ]; then
    kill "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
  rm -rf "$WORK"
}
trap cleanup EXIT
echo "Evidence: $OUT"

UI="$ROOT/dev/checks/shared/web"
RENDER="$ROOT/device/windows/card/render"
if [ ! -f "$UI/node_modules/puppeteer-core/package.json" ]; then
  npm ci --prefix "$UI" --ignore-scripts --prefer-offline --no-audit --no-fund
fi
if [ ! -s "$RENDER/build/puppeteer.cjs" ] || [ ! -s "$RENDER/build/NOTICES.txt" ] || [ "$RENDER/bundle.cjs" -nt "$RENDER/build/puppeteer.cjs" ] || [ "$RENDER/package-lock.json" -nt "$RENDER/build/puppeteer.cjs" ]; then
  python3 -B "$ROOT/dev/release/bundle_windows_cards.py" install-renderer "$RENDER"
fi
LAUNCHER="$ROOT/device/windows/build/install/reduction/bin/reduction"
if [ "${FORCE_BUILD:-0}" = 1 ] || [ ! -x "$LAUNCHER" ]; then
  "$GRADLE" -q :desktop:installDist
fi

export CHROME_PATH="${CHROME_PATH:-$(command -v google-chrome || command -v chromium || true)}"
if [ ! -x "$CHROME_PATH" ]; then echo "Set CHROME_PATH to a local Chromium executable." >&2; exit 1; fi
export CHROME_NO_SANDBOX="${CHROME_NO_SANDBOX:-1}"
PORT="$(python3 - "${PORT:-0}" <<'PY'
import socket, sys
with socket.socket() as probe:
    probe.bind(("127.0.0.1", int(sys.argv[1])))
    print(probe.getsockname()[1])
PY
)"
export PORT REDUCTION_ROOT="$ROOT"
export REDUCTION_CONFIG_DIR="$WORK/config" REDUCTION_DATA_DIR="$WORK/data" REDUCTION_TOOLS_DIR="$WORK/tools"
export REDUCTION_VERIFY_TOKEN="$(basename "$WORK")" REDUCTION_VERIFY_SAMPLES="$OUT/samples"
HOME_DIR="$WORK/home"
MOUNT="$HOME_DIR/mounts/demo"
mkdir -p "$REDUCTION_CONFIG_DIR" "$MOUNT/src" "$MOUNT/sub" "$OUT/records" "$OUT/samples"
printf 'const a = 1;\n\tif (a < 2 && a > 0) {\n\t\tconsole.log("<&>", \x60x\x60);\n\t}\n' > "$MOUNT/hello.js"
printf '# Title\n\n第一段  公开 中点\n' > "$MOUNT/README.md"
printf 'secret\n' > "$MOUNT/.secret"
printf 'inside sub\n' > "$MOUNT/src/inner.txt"
printf 'outside\n' > "$HOME_DIR/outside.txt"
printf '\x00\x01binary' > "$MOUNT/blob.bin"
printf '%s\n' "$REDUCTION_VERIFY_TOKEN" > "$MOUNT/fixture-token.txt"
ln -s "$HOME_DIR/outside.txt" "$MOUNT/link.txt"
python3 - "$MOUNT" <<'PY'
import json, os, sys
from pathlib import Path
config = Path(os.environ["REDUCTION_CONFIG_DIR"])
(config / "card-sources.json").write_text(json.dumps({"demo":sys.argv[1], os.environ["REDUCTION_VERIFY_TOKEN"]:sys.argv[1]}))
PY

JAVA_OPTS="-Duser.home=$HOME_DIR" "$LAUNCHER" "$PORT" > "$OUT/records/desktop-server.log" 2>&1 &
SERVER_PID=$!
for _ in $(seq 1 60); do
  if ! kill -0 "$SERVER_PID" 2>/dev/null; then cat "$OUT/records/desktop-server.log"; exit 1; fi
  if curl -sf -H 'X-Reduction: 1' -X POST --data '[]' "http://127.0.0.1:$PORT/bridge/cardSourceFolders" >/dev/null; then break; fi
  sleep 0.5
done
REDUCTION_VERIFY_MOUNT="$MOUNT" node "$HERE/ui_check.mjs" > "$OUT/records/ui-check.json"
python3 "$HERE/export_check.py" --output-dir "$OUT/samples" > "$OUT/records/export-check.json"
node "$HERE/pdf_shot.mjs" "$OUT/samples/source-copy-pdf.pdf" "$OUT/samples/source-copy-pdf-page.png"
cat "$OUT/records/ui-check.json" "$OUT/records/export-check.json"
