#!/usr/bin/env bash
# Validate the one toolchain that local builds and the release worker share.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
. "$ROOT/dev/build/env.sh"
errors=()
fail() { errors+=("$*"); }
need() { command -v "$1" >/dev/null 2>&1 || fail "missing command: $1"; }
version_major() { printf '%s' "${1#v}" | cut -d. -f1; }

need git; need curl; need unzip; need flock

if [ -z "${PYTHON:-}" ] || [ ! -x "$PYTHON" ]; then
  fail "PYTHON is not executable; run dev/build/bootstrap-dev.sh"
else
  actual="$("$PYTHON" -c 'import sys; print("%d.%d" % sys.version_info[:2])' 2>/dev/null || true)"
  [ "$actual" = "3.12" ] || fail "Python 3.12 required, found ${actual:-unknown} at $PYTHON; run dev/build/bootstrap-dev.sh"
fi

if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
  fail "JAVA_HOME must point at a JDK 17"
else
  java_version="$("$JAVA_HOME/bin/java" -version 2>&1 | head -1)"
  [[ "$java_version" == *'"17.'* ]] || fail "JDK 17 required, found $java_version"
fi

if [ "$GRADLE" = "$ROOT/gradlew" ]; then
  grep -q 'gradle-8\.9-' "$ROOT/dev/build/gradle/wrapper/gradle-wrapper.properties" 2>/dev/null ||
    fail "Gradle wrapper 8.9 is required"
else
  gradle_version="$("$GRADLE" --version 2>/dev/null | awk '/^Gradle /{print $2; exit}')"
  [ "$gradle_version" = "8.9" ] || fail "Gradle 8.9 required, found ${gradle_version:-unknown} at $GRADLE"
fi

if [ -z "${NODE:-}" ] || [ ! -x "$NODE" ]; then
  fail "node is required (Node 22+; CI uses 22)"
else
  node_version="$("$NODE" -p 'process.versions.node' 2>/dev/null || true)"
  [ "$(version_major "$node_version")" = "22" ] || fail "Node 22 required, found ${node_version:-unknown}"
fi

if [ -z "${ANDROID_HOME:-}" ]; then
  fail "ANDROID_HOME is required"
else
  [ -d "$ANDROID_HOME/platforms/android-35" ] || fail "Android platform 35 missing under $ANDROID_HOME"
  [ -d "$ANDROID_HOME/build-tools/35.0.0" ] || fail "Android build-tools 35.0.0 missing under $ANDROID_HOME"
fi

if [ -n "${REDUCTION_WINDOWS_JAVA_HOME:-}" ]; then
  windows_java="$(wslpath -u "$REDUCTION_WINDOWS_JAVA_HOME" 2>/dev/null || true)"
  if [ -z "$windows_java" ] || [ ! -x "$windows_java/bin/javac.exe" ]; then
    fail "REDUCTION_WINDOWS_JAVA_HOME does not contain javac.exe"
  fi
fi

if ((${#errors[@]})); then
  printf 'toolchain check failed:\n' >&2
  printf '  - %s\n' "${errors[@]}" >&2
  exit 1
fi
printf 'toolchain: python %s, java 17, gradle 8.9, node %s, android 35\n' \
  "$("$PYTHON" -c 'import sys; print(sys.version.split()[0])')" \
  "$("$NODE" -p 'process.versions.node')"
