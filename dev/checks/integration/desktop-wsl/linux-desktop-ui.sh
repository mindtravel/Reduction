#!/usr/bin/env bash
# Build :dev:checks:integration:desktop-wsl:testClasses and :platform:wsl:installDist first.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../../.." && pwd)
classes=${REDUCTION_TEST_CLASSPATH:-$root/dev/checks/integration/desktop-wsl/build/classes/kotlin/test:$root/platform/wsl/build/install/reduction/lib/*}
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
export HOME="$work/home" XDG_DATA_HOME="$work/data" XDG_CONFIG_HOME="$work/config" XDG_RUNTIME_DIR="$work/runtime"
export XDG_CURRENT_DESKTOP=GNOME
unset WAYLAND_DISPLAY DBUS_SESSION_BUS_ADDRESS WSL_INTEROP
export REDUCTION_OPEN_RECEIPT="$work/folder with 空格/folder-opened"
mkdir -p "$HOME" "$XDG_DATA_HOME/applications" "$XDG_CONFIG_HOME" "$XDG_RUNTIME_DIR" "$(dirname "$REDUCTION_OPEN_RECEIPT")"
chmod 700 "$XDG_RUNTIME_DIR"
cat > "$work/manager" <<'MANAGER'
#!/bin/sh
printf '%s\n' "$1" > "$REDUCTION_OPEN_RECEIPT"
MANAGER
chmod +x "$work/manager"
cat > "$XDG_DATA_HOME/applications/reduction-test-manager.desktop" <<DESKTOP
[Desktop Entry]
Type=Application
Name=Reduction test file manager
Exec="$work/manager" %f
MimeType=inode/directory;
DESKTOP
cat > "$XDG_CONFIG_HOME/mimeapps.list" <<'MIME'
[Default Applications]
inode/directory=reduction-test-manager.desktop;
MIME
xvfb-run -a dbus-run-session -- bash -c '
  export REDUCTION_TEST_DISPLAY=$DISPLAY
  exec timeout 60s java -Duser.home="$HOME" -cp "$1" com.mindtravel.reduction.checks.desktopwsl.LinuxDesktopUiProbe "$2"
' probe "$classes" "$(dirname "$REDUCTION_OPEN_RECEIPT")"
