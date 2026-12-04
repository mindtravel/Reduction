#!/usr/bin/env bash
# Install or repair the repo-owned Python and Node toolchain from dev/build/toolchain.json.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TOOLCHAIN="$ROOT/dev/build/toolchain.py"

case "${1:-}" in
  "") check_only=0 ;;
  --check) check_only=1 ;;
  *)
    echo "usage: bash dev/build/bootstrap-dev.sh [--check]" >&2
    exit 2 ;;
esac
[ "$#" -le 1 ] || { echo "usage: bash dev/build/bootstrap-dev.sh [--check]" >&2; exit 2; }

command -v python3 >/dev/null 2>&1 || {
  echo "python3 is required to read dev/build/toolchain.json" >&2
  exit 1
}
value() { python3 -B "$TOOLCHAIN" value "$1"; }
list() { python3 -B "$TOOLCHAIN" list "$1"; }

PY_VERSION="$(value python.version)"
NODE_VERSION="$(value node.version)"
mapfile -t PY_PACKAGES < <(list python.packages)
mapfile -t NODE_PACKAGES < <(list node.packages)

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

if [ "$check_only" = 1 ]; then
  exec bash "$ROOT/dev/build/check-toolchain.sh"
fi

if git -C "$ROOT" rev-parse --git-dir >/dev/null 2>&1; then
  git -C "$ROOT" config core.hooksPath .githooks
fi

if ! command -v uv >/dev/null 2>&1; then
  echo "uv is required to provision Python $PY_VERSION: https://docs.astral.sh/uv/" >&2
  exit 1
fi

if [ ! -x "$ROOT/.venv/bin/python3" ]; then
  uv venv --python "$PY_VERSION" "$ROOT/.venv"
else
  actual="$("$ROOT/.venv/bin/python3" -c 'import sys; print("%d.%d.%d" % sys.version_info[:3])')"
  if ! python3 -B "$TOOLCHAIN" match python.version "$actual"; then
    echo "repairing .venv: expected Python $PY_VERSION, found $actual" >&2
    if [ -L "$ROOT/.venv" ]; then
      # Replace a shared link with a repo-local environment instead of clearing its target.
      rm -f "$ROOT/.venv"
      uv venv --python "$PY_VERSION" "$ROOT/.venv"
    else
      uv venv --clear --python "$PY_VERSION" "$ROOT/.venv"
    fi
  fi
fi

for package in "${PY_PACKAGES[@]}"; do
  [ -n "$package" ] || continue
  if ! python3 -B "$TOOLCHAIN" has-python-package "$ROOT/.venv/bin/python3" "$package"; then
    echo "installing Python package $package" >&2
    uv pip install --python "$ROOT/.venv/bin/python3" "$package"
  fi
done

node_bin="$ROOT/.tools/node/node_modules/.bin/node"
install_node=1
if [ -x "$node_bin" ] && python3 -B "$TOOLCHAIN" match node.version "$("$node_bin" --version)"; then
  install_node=0
fi
if [ "$install_node" = 1 ]; then
  command -v npm >/dev/null 2>&1 || { echo "npm is required to provision Node $NODE_VERSION" >&2; exit 1; }
  mkdir -p "$ROOT/.tools/node"
  npm install --prefix "$ROOT/.tools/node" "node@$NODE_VERSION" --no-audit --no-fund
fi
for package in "${NODE_PACKAGES[@]}"; do
  [ -n "$package" ] || continue
  [ "$package" = node ] && continue
  npm install --prefix "$ROOT/.tools/node" "$package" --no-audit --no-fund
done

bash "$ROOT/dev/build/check-toolchain.sh"
