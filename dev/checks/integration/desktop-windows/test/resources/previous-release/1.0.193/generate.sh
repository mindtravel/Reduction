#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
commit=${1:-8eb9a16e1883f756641a922de0e2dd17da55efda}
work=$(mktemp -d /tmp/reduction-prior-fixture-XXXXXX)
cleanup() {
  git -C "$root" worktree remove --force "$work/previous" >/dev/null 2>&1 || true
  rm -rf -- "$work"
}
trap cleanup EXIT
git -C "$root" worktree add --detach "$work/previous" "$commit"
cp "$here/PreviousReleaseFixtureWriterTest.kt.tmpl" "$work/previous/app/desktop-host/test/PriorReleaseFixtureWriterTest.kt"
(
  cd "$work/previous"
  export JAVA_HOME=${JAVA_HOME:-/home/mindtravel/tools/jdk-17.0.2}
  export ANDROID_HOME=${ANDROID_HOME:-/home/mindtravel/android-sdk}
  export PYTHONPATH="$PWD"
  timeout 900 /home/mindtravel/reduction-tasks/.bin/gradlew-polite ./gradlew :app:desktop-host:test \
    --tests 'com.mindtravel.reduction.app.desktophost.PriorReleaseFixtureWriterTest' --console=plain
)
generated=$(find "$work/previous" -path '*/build/prior-fixture-out/work' -type d | head -1)
test -n "$generated"
cp "$generated/data/personal.sqlite3" "$here/personal.sqlite3"
cp "$generated/config/settings-key.v1" "$here/settings-key.v1"
cp "$generated/config/settings.json" "$here/settings.json"
python3 - "$here/personal.sqlite3" <<'PY'
import sqlite3, sys
db = sqlite3.connect(sys.argv[1])
assert db.execute("PRAGMA user_version").fetchone()[0] == 3
assert db.execute("PRAGMA application_id").fetchone()[0] == 1347176770
assert db.execute("PRAGMA journal_mode=DELETE").fetchone()[0] == "delete"
db.execute("PRAGMA page_size=1024")
db.execute("VACUUM")
db.commit()
db.close()
PY
ls -l "$here/personal.sqlite3" "$here/settings-key.v1" "$here/settings.json"
