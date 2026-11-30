#!/usr/bin/env bash
# Builds the phone app: dist/Reduction-v<version>.apk
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/env.sh"
VERSION_CODE="${VERSION_CODE:-$(sed -n 's/^versionCode=//p' "$ROOT/dev/release/version.properties" | tr -d '\r')}"
VERSION_NAME="${VERSION_NAME:-$(sed -n 's/^versionName=//p' "$ROOT/dev/release/version.properties" | tr -d '\r')}"

cd "$ROOT"
if [[ "$VERSION_NAME" == */* || "$VERSION_NAME" == *'\'* ]]; then
  echo 'Version names cannot include path separators' >&2
  exit 1
fi
mkdir -p dist
exec 9>>dist/.publish.lock
flock -n 9 || { echo '已有发布或本地构建正在执行' >&2; exit 1; }
if [[ -e dist/.android-release/owner.json ]]; then
  python3 - "$VERSION_NAME" <<'PY'
import json, sys
from pathlib import Path
owner = json.loads(Path("dist/.android-release/owner.json").read_bytes())
if owner["target"] == sys.argv[1]:
    sys.exit("This APK belongs to a pending release; resume its original state")
PY
fi
$GRADLE --no-daemon -PappVersionCode="$VERSION_CODE" -PappVersionName="$VERSION_NAME" \
  -PupdateManifestUrl="$REDUCTION_UPDATE_MANIFEST" assembleRelease 9>&-

output="dist/Reduction-v${VERSION_NAME}.apk"
stage_dir=$(mktemp -d dist/.build-apk-XXXXXXXX)
staged="$stage_dir/output.apk"
trap 'rm -f -- "$staged"; rmdir -- "$stage_dir"' EXIT
cp -- platform/android/build/outputs/apk/release/android-release.apk "$staged"
if [[ -f dist/manifest.json ]]; then
  python3 - "$output" "$staged" <<'PY'
import hashlib, json, sys
from pathlib import Path
target, staged = map(Path, sys.argv[1:])
manifest = json.loads((target.parent / "manifest.json").read_bytes())
if manifest["apk"] == target.name:
    with staged.open("rb") as data:
        if hashlib.file_digest(data, "sha256").hexdigest() != manifest["sha256"]:
            sys.exit("Local build differs from the published APK; choose a new version")
PY
fi
if [[ ! -e "$output" && ! -L "$output" ]]; then mv -nT -- "$staged" "$output"; fi
if [[ -e "$staged" ]] && { [[ ! -f "$output" || -L "$output" ]] || ! cmp -s -- "$staged" "$output"; }; then
  echo "Existing APK has different bytes: $output" >&2
  exit 1
fi
echo "APK: $ROOT/$output"
