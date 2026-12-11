#!/usr/bin/env bash
# Tier 1: compile and test only the Gradle projects touched by the files changed against a
# base, plus the projects that depend on them. One Gradle invocation. Non-Gradle changes are
# routed to their own checks instead of pretending they have a Gradle task.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
cd "$ROOT"
. dev/build/env.sh

usage() {
  echo "usage: bash dev/build/iterate.sh [--base REF] [--compile-only]" >&2
}

base=HEAD
mode=test
while [ "$#" -gt 0 ]; do
  case "$1" in
    --base) [ "$#" -ge 2 ] || { usage; exit 2; }; base=$2; shift 2 ;;
    --compile-only) mode=compile; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown argument: $1" >&2; usage; exit 2 ;;
  esac
done

git rev-parse --verify --quiet "$base^{commit}" >/dev/null || {
  echo "iterate: base '$base' is not a commit" >&2
  exit 2
}

mapfile -t changed < <({
  git diff --name-only "$base" -- .
  git ls-files --others --exclude-standard
} | sort -u)
if [ "${#changed[@]}" -eq 0 ]; then
  echo "iterate: no changed files against $base"
  exit 0
fi

release_files=()
windows_fixtures=()
gradle_candidates=()
for file in "${changed[@]}"; do
  case "$file" in
    dev/release/*) release_files+=("$file") ;;
    dev/checks/platform/windows/*.ps1) windows_fixtures+=("$file") ;;
    *) gradle_candidates+=("$file") ;;
  esac
done

wait_for_release_lock() {
  local lock=/mnt/c/Users/mindtravel/source/Reduction/.git/reduction-release.lock
  [ -e "$lock" ] || return 0
  while ! flock -n "$lock" true; do
    echo "release running; sleeping 120s" >&2
    sleep 120
  done
}

has_project_ancestor() {
  local dir
  dir="$(dirname -- "$1")"
  while [ "$dir" != "." ] && [ "$dir" != "/" ]; do
    if [ -f "$dir/build.gradle.kts" ] || [ -f "$dir/build.gradle" ]; then
      return 0
    fi
    local parent
    parent="$(dirname -- "$dir")"
    [ "$parent" = "$dir" ] && break
    dir=$parent
  done
  return 1
}

gradle_files=()
for file in "${gradle_candidates[@]}"; do
  if has_project_ancestor "$file"; then gradle_files+=("$file"); fi
done

status=0
failed=0
start_ms=$(date +%s%3N)

if [ "${#release_files[@]}" -gt 0 ]; then
  echo "iterate: ${#release_files[@]} release file(s) changed; running Python release tests"
  set +e
  PYTHONPATH="$ROOT" "${PYTHON:-python3}" -m unittest discover -s dev/release -p 'test_*.py'
  status=$?
  set -e
  if [ "$status" -ne 0 ]; then
    echo "iterate: Python release tests failed" >&2
    failed=1
  fi
fi

if [ "${#windows_fixtures[@]}" -gt 0 ]; then
  echo "iterate: Windows fixture scripts affected:"
  set +e
  PYTHONPATH="$ROOT" "${PYTHON:-python3}" - "${windows_fixtures[@]}" <<'PY'
import os, sys
root = os.getcwd()
sys.path.insert(0, os.path.join(root, 'dev', 'release'))
try:
    from windows_checks import CHECKS
except Exception:  # Keep the hint useful when the release tooling is incomplete.
    for path in sys.argv[1:]:
        print('  ' + path + ' (run with pwsh -File ' + path + ')')
    raise SystemExit(0)
seen = set()
for path in sys.argv[1:]:
    matched = [check for check in CHECKS if path in check.scripts]
    if not matched:
        print('  ' + path + ' has no release check; run it with pwsh -File ' + path)
        continue
    for check in matched:
        if check.id in seen:
            continue
        seen.add(check.id)
        print('  check ' + check.id + ' (' + check.suite + ') for ' + path)
        print('    fixtures: ' + ' '.join(check.scripts))
PY
  win_status=$?
  set -e
  [ "$win_status" -eq 0 ] || echo "iterate: Windows fixture lookup failed" >&2
fi

if [ "${#gradle_files[@]}" -gt 0 ]; then
  files_tmp=$(mktemp "${TMPDIR:-/tmp}/reduction-iterate-files-XXXXXX")
  plan_tmp=$(mktemp "${TMPDIR:-/tmp}/reduction-iterate-plan-XXXXXX")
  cleanup() { rm -f -- "$files_tmp" "$plan_tmp" "$plan_tmp.graph.json"; }
  trap cleanup EXIT
  trap 'exit 130' INT TERM
  printf '%s\n' "${gradle_files[@]}" > "$files_tmp"
  export REDUCTION_ITERATE_FILES="$files_tmp" REDUCTION_ITERATE_MODE="$mode"
  export REDUCTION_ITERATE_PLAN="$plan_tmp" REDUCTION_ITERATE_ROOT="$ROOT"

  gradle_bin=${GRADLE:-$ROOT/gradlew}
  serial=${REDUCTION_SERIAL_GRADLE:-$HOME/reduction-tasks/.bin/gradlew-serial}
  if [ -x "$serial" ]; then
    gradle_cmd=("$serial" "$gradle_bin")
  else
    gradle_cmd=("$gradle_bin")
  fi

  echo "iterate: one Gradle invocation (mode=$mode)"
  wait_for_release_lock
  set +e
  "${gradle_cmd[@]}" --console=plain -I dev/build/iterate.gradle iterate
  status=$?
  set -e
  [ "$status" -eq 0 ] || failed=1
else
  echo "iterate: changed files are outside every Gradle project; no Gradle work"
fi

end_ms=$(date +%s%3N)
echo "iterate: wall $(( (end_ms - start_ms) / 1000 ))s"
if [ "$failed" -ne 0 ]; then exit 1; fi
exit 0
