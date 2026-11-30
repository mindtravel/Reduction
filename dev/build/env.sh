# Shared build environment. Machine-specific settings stay in ignored dev/local/local.env.
# See dev/local/local.env.example. Existing checkouts may still use the former root location.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
if [ -f "$ROOT/dev/local/local.env" ]; then
  . "$ROOT/dev/local/local.env"
elif [ -f "$ROOT/local.env" ]; then
  . "$ROOT/local.env"
fi
[ -n "${JAVA_HOME:-}" ] && export JAVA_HOME && export PATH="$JAVA_HOME/bin:$PATH"
[ -n "${ANDROID_HOME:-}" ] && export ANDROID_HOME && export ANDROID_SDK_ROOT="$ANDROID_HOME"
# Gradle: the one named in local.env, else the wrapper that comes with the sources.
GRADLE="${GRADLE:-$ROOT/gradlew}"
# Where the phone app looks for updates; empty means it does not look.
export REDUCTION_UPDATE_MANIFEST="${REDUCTION_UPDATE_MANIFEST:-}"
# A native Windows JDK compiles acceptance fixtures; the packaged Windows runtime can be a JRE.
export REDUCTION_WINDOWS_JAVA_HOME="${REDUCTION_WINDOWS_JAVA_HOME:-}"
