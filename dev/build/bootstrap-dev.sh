#!/usr/bin/env bash
# Create the repo-owned Python interpreter used by local builds and release.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
if ! command -v uv >/dev/null 2>&1; then
  echo "uv is required to provision Python 3.12: https://docs.astral.sh/uv/" >&2
  exit 1
fi
# A link that resolves to itself (or anywhere outside the repo) is not a toolchain; rebuild it.
for dir in .venv .tools; do
  if [ -L "$ROOT/$dir" ]; then
    target="$(readlink -f "$ROOT/$dir" 2>/dev/null || true)"
    if [ -z "$target" ] || [ "$target" = "$ROOT/$dir" ] || [ ! -d "$target" ]; then
      echo "repairing $dir: link points at '$target'" >&2
      rm -f "$ROOT/$dir"
    fi
  fi
done
if [ ! -x "$ROOT/.venv/bin/python3" ]; then
  uv venv --python 3.12 "$ROOT/.venv"
fi
"$ROOT/.venv/bin/python3" - <<'PY'
import sys
if sys.version_info[:2] != (3, 12):
    raise SystemExit("Expected Python 3.12, got %s" % sys.version.split()[0])
print("python:", sys.version.split()[0])
PY
if [ ! -x "$ROOT/.tools/node/node_modules/.bin/node" ]; then
  command -v npm >/dev/null 2>&1 || { echo "npm is required to provision Node 22" >&2; exit 1; }
  mkdir -p "$ROOT/.tools/node"
  npm install --prefix "$ROOT/.tools/node" node@22 --no-audit --no-fund
fi
"$ROOT/.tools/node/node_modules/.bin/node" --version
