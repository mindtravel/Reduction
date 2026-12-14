#!/usr/bin/env bash
set -euo pipefail

SOURCE="$SRCROOT/../../build/generated/webAssets"
DEST="$TARGET_BUILD_DIR/$UNLOCALIZED_RESOURCES_FOLDER_PATH"
mkdir -p "$DEST/WebAssets" "$DEST/Harness"
/usr/bin/ditto "$SOURCE" "$DEST/WebAssets"
/usr/bin/ditto "$SRCROOT/../../build/generated/skins/release" "$DEST/WebAssets"
/usr/bin/ditto "$SRCROOT/../../build/generated/documentCatalog" "$DEST/WebAssets"
test -s "$DEST/WebAssets/js/core/skin-catalog.js"
test -s "$DEST/WebAssets/js/features/cards/document-catalog.js"
/usr/bin/ditto "$SRCROOT/Harness" "$DEST/Harness"
/usr/bin/ditto "$SRCROOT/Resources" "$DEST/WebAssets"
