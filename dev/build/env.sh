# Shared build environment. Machine-specific settings stay in ignored dev/local/local.env.
# See dev/local/local.env.example. Existing checkouts may still use the former root location.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
if [ -f "$ROOT/dev/local/local.env" ]; then
  . "$ROOT/dev/local/local.env"
elif [ -f "$ROOT/local.env" ]; then
  . "$ROOT/local.env"
fi
# The repo-local interpreter is the normal path. It also makes `python3` in
# Gradle/Exec and release helpers point at the same version as CI.
if ! command -v uv >/dev/null && [ -x "${HOME:-}/.local/bin/uv" ]; then
  # wsl.exe -e bash skips the login profile that normally exposes uv.
  export PATH="$PATH:$HOME/.local/bin"
fi
if [ -x "$ROOT/.venv/bin/python3" ]; then
  PYTHON="$ROOT/.venv/bin/python3"
elif [ -z "${PYTHON:-}" ]; then
  if command -v python3.12 >/dev/null 2>&1; then
    PYTHON="$(command -v python3.12)"
  else
    PYTHON="$(command -v python3 2>/dev/null || true)"
  fi
fi
if [ -n "${PYTHON:-}" ]; then
  export PYTHON
  export PATH="$(dirname "$PYTHON"):$PATH"
fi
[ -n "${JAVA_HOME:-}" ] && export JAVA_HOME && export PATH="$JAVA_HOME/bin:$PATH"
[ -n "${ANDROID_HOME:-}" ] && export ANDROID_HOME && export ANDROID_SDK_ROOT="$ANDROID_HOME"
if [ -x "$ROOT/.tools/node/node_modules/.bin/node" ]; then
  NODE="$ROOT/.tools/node/node_modules/.bin/node"
elif [ -z "${NODE:-}" ]; then
  NODE="$(command -v node 2>/dev/null || true)"
fi
if [ -n "${NODE:-}" ]; then
  export NODE
  export PATH="$(dirname "$NODE"):$PATH"
fi
# Gradle: the wrapper is the canonical version; local.env may select a different
# executable only for an explicit experiment.
GRADLE="${GRADLE:-$ROOT/gradlew}"
export GRADLE
# A native Windows JDK compiles acceptance fixtures; the packaged Windows runtime can be a JRE.
export REDUCTION_WINDOWS_JAVA_HOME="${REDUCTION_WINDOWS_JAVA_HOME:-}"
