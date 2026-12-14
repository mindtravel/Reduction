#!/bin/bash
set -eu
umask 077
work="$PWD/build/verify-ios/current/desktop"
web="$PWD/build/generated/webAssets:$PWD/app/desktop-host/resources"
export REDUCTION_ROOT="${REDUCTION_MAC_RESOURCES:-/Applications/Reduction.app/Contents/Resources}"
service="${REDUCTION_CHECK_SERVICE:-$REDUCTION_ROOT/service}"
export REDUCTION_DATA_DIR="$work/data" REDUCTION_CONFIG_DIR="$work/config" REDUCTION_TOOLS_DIR="$work/tools"
export REDUCTION_NODE="$REDUCTION_ROOT/node" REDUCTION_PYTHON="$REDUCTION_ROOT/python/bin/python3"
export TMPDIR="$work/scratch" REDUCTION_DESKTOP_PARENTED=1
mkdir -p "$PWD/build/verify-ios/current"
mkdir "$work"
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$TMPDIR" "$REDUCTION_DATA_DIR" "$REDUCTION_CONFIG_DIR" "$REDUCTION_TOOLS_DIR"
cd "$work"
"$REDUCTION_ROOT/runtime/bin/java" -Djava.io.tmpdir="$TMPDIR" -Duser.home="$work" -Djava.net.preferIPv4Stack=true \
  -cp "$web:$service/*" com.mindtravel.reduction.app.desktophost.DesktopEntryKt 18780
