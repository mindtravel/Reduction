#!/usr/bin/env bash
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/../../dev/build/env.sh"
cd "$ROOT"
[ "$(uname -s)" = Darwin ] || { echo "请在 macOS 上构建 Reduction.app。" >&2; exit 1; }

if [ -z "${JAVA_HOME:-}" ]; then
  JAVA_HOME="$(/usr/libexec/java_home -F -v 17)"
fi
export JAVA_HOME
for program in java jdeps jlink; do
  [ -x "$JAVA_HOME/bin/$program" ] || { echo "构建需要完整的 JDK 17，请在 local.env 中设置 JAVA_HOME。" >&2; exit 1; }
done

WORK="$ROOT/build/macos"
mkdir -p "$WORK" "$ROOT/dist"
STAGE="$WORK/package"
mkdir "$STAGE" || { echo "已有 macOS 构建目录，请检查是否有构建正在运行。" >&2; exit 1; }
trap 'rm -rf "$STAGE"' EXIT
mkdir -p "$WORK/scratch" "$WORK/swift-cache" "$STAGE/Reduction.iconset"
export TMPDIR="$WORK/scratch"

export UV_PYTHON_INSTALL_DIR="$WORK/python"
export UV_CACHE_DIR="$WORK/uv-cache"
uv python install --no-bin 3.12
PYTHON="$(uv python find --managed-python 3.12)"
export PYTHON
export PATH="$(dirname "$PYTHON"):$PATH"
uv pip install --python "$PYTHON" --target "$WORK/readers" -r "$HERE/card-requirements.txt"
RENDER="$ROOT/app/desktop-host/card/render"
npm ci --no-fund --no-audit --prefix "$RENDER"
npm run --prefix "$RENDER" bundle
"$GRADLE" :platform:macos:installDist
LIBS="$ROOT/platform/macos/build/install/reduction/lib"
APP="$STAGE/Reduction.app"
CONTENTS="$APP/Contents"
RESOURCES="$CONTENTS/Resources"
mkdir -p "$CONTENTS/MacOS" "$RESOURCES/service"
cp "$HERE/Info.plist" "$CONTENTS/Info.plist"
cp "$HERE/PetLens.metal" "$RESOURCES/PetLens.metal"
cp "$ROOT/LICENSE" "$RESOURCES/LICENSE"
cp "$LIBS/"*.jar "$RESOURCES/service/"

CARD="$RESOURCES/app/desktop-host/card"
mkdir -p "$CARD/render/build" "$RESOURCES/platform/macos" "$RESOURCES/build/generated/webAssets/plugins/card"
cp "$RENDER/../"*.py "$CARD/"
cp "$RENDER/export.mjs" "$RENDER/modules.json" "$CARD/render/"
cp "$RENDER/build/puppeteer.cjs" "$CARD/render/build/"
cp "$ROOT/platform/macos/workspace.py" "$RESOURCES/platform/macos/"
cp -L "$NODE" "$RESOURCES/node"
rsync -a --exclude='__pycache__' --exclude='*.pyc' "$(dirname "$PYTHON")/../" "$RESOURCES/python/"
rsync -a --exclude='__pycache__' "$WORK/readers/" "$RESOURCES/python/lib/python3.12/site-packages/"
WEB="$ROOT/build/generated/webAssets"
mkdir -p "$RESOURCES/build/generated/webAssets/vendor"
rsync -a "$WEB/plugins/card/" "$RESOURCES/build/generated/webAssets/plugins/card/"
cp "$WEB/vendor/marked.umd.js" "$WEB/vendor/MARKED-LICENSE.md" "$RESOURCES/build/generated/webAssets/vendor/"
ROUTES="plugin/standard/cards/format/resources/com/mindtravel/reduction/plugin/standard/cards/format"
mkdir -p "$RESOURCES/$ROUTES"
cp "$ROOT/$ROUTES/"*.json "$RESOURCES/$ROUTES/"

MODULES="$("$JAVA_HOME/bin/jdeps" --ignore-missing-deps --multi-release 17 --class-path "$LIBS/*" \
  --print-module-deps "$LIBS/desktop-host.jar" "$LIBS/desktop-macos.jar")"
"$JAVA_HOME/bin/jlink" --add-modules "$MODULES,jdk.crypto.ec,jdk.unsupported,java.sql,java.desktop,jdk.httpserver,java.naming,java.net.http" --strip-debug --no-header-files --no-man-pages \
  --compress=2 --output "$RESOURCES/runtime"

ARCH="$(uname -m)"
xcrun swiftc -swift-version 5 -O -target "$ARCH-apple-macos14.4" -module-cache-path "$WORK/swift-cache" \
  -Xlinker -sectcreate -Xlinker __TEXT -Xlinker __info_plist -Xlinker "$CONTENTS/Info.plist" \
  "$HERE/"*.swift -o "$CONTENTS/MacOS/Reduction"

ICON="$ROOT/app/desktop-host/resources/icon.png"
for size in 16 32 128 256 512; do
  sips -z "$size" "$size" "$ICON" --out "$STAGE/Reduction.iconset/icon_${size}x${size}.png" >/dev/null
  sips -z "$((size * 2))" "$((size * 2))" "$ICON" --out "$STAGE/Reduction.iconset/icon_${size}x${size}@2x.png" >/dev/null
done
iconutil -c icns "$STAGE/Reduction.iconset" -o "$RESOURCES/Reduction.icns"
codesign --force --sign "${REDUCTION_MACOS_SIGNING_IDENTITY:--}" "$APP"
codesign --verify --strict "$APP"

OUTPUT="$ROOT/dist/Reduction.app"
if [ -e "$OUTPUT" ]; then mv "$OUTPUT" "$STAGE/Previous.app"; fi
if ! mv "$APP" "$OUTPUT"; then
  if [ -e "$STAGE/Previous.app" ]; then mv "$STAGE/Previous.app" "$OUTPUT"; fi
  exit 1
fi
printf 'macOS 应用：%s\n' "$OUTPUT"
