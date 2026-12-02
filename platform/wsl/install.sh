#!/usr/bin/env bash
# Sets Reduction up as an application on this computer:
#   - builds it
#   - fetches the audio tools it uses for the loudspeakers and the microphone, into its own folder
# Run again after updating the Linux backend.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
checkout="$(cd "$HERE/../.." && pwd)"
DATA="${REDUCTION_DATA_DIR:-$HOME/.local/share/reduction}"
TOOLS="${REDUCTION_TOOLS_DIR:-$HOME/.local/lib/reduction}"
for path in "$DATA" "$TOOLS" "${REDUCTION_AUDIO_DIR:-$TOOLS/audio}" "${REDUCTION_CARD_READERS_DIR:-$TOOLS/card-readers}"; do
  [[ $path == /* ]] || { echo "Installation directories must be absolute" >&2; exit 2; }
done

echo "== CARD 渲染依赖"
python3 -B "$checkout/dev/release/bundle_windows_cards.py" install-renderer "$checkout/app/desktop-host/card/render"
echo "== 构建"
. "$checkout/dev/build/env.sh"
( cd "$ROOT" && $GRADLE -q :platform:wsl:installDist )
"$HERE/start.sh" restart

echo "== CARD 文件读取器"
READERS="${REDUCTION_CARD_READERS_DIR:-$TOOLS/card-readers}"
if [ ! -x "$READERS/usr/bin/catdoc" ] || [ ! -d "$READERS/usr/lib/python3/dist-packages/xlrd" ]; then
  mkdir -p "$READERS/debs"
  (cd "$READERS/debs" && apt-get download catdoc python3-xlrd && for pkg in *.deb; do dpkg-deb -x "$pkg" "$READERS"; done)
fi
echo "== 音频工具"
AUDIO="${REDUCTION_AUDIO_DIR:-$TOOLS/audio}"
if command -v pacat >/dev/null 2>&1; then
  echo "系统里已有 pacat"
elif [ -x "$AUDIO/usr/bin/pacat" ] && ! LD_LIBRARY_PATH="$AUDIO/usr/lib/x86_64-linux-gnu:$AUDIO/usr/lib/x86_64-linux-gnu/pulseaudio" ldd "$AUDIO/usr/bin/pacat" | grep -q "not found"; then
  echo "已在 $AUDIO"
else
  # From the system's own package source, unpacked into this folder: nothing is installed system-wide.
  mkdir -p "$AUDIO/debs" && cd "$AUDIO/debs"
  apt-get download pulseaudio-utils libpulse0 libsndfile1 libasyncns0 libflac14 libmp3lame0 libmpg123-0t64 >/dev/null
  for deb in *.deb; do dpkg -x "$deb" "$AUDIO"; done
  missing="$(LD_LIBRARY_PATH="$AUDIO/usr/lib/x86_64-linux-gnu:$AUDIO/usr/lib/x86_64-linux-gnu/pulseaudio" ldd "$AUDIO/usr/bin/pacat" | grep "not found" || true)"
  [ -z "$missing" ] && echo "已取到 $AUDIO" || { echo "音频工具还缺这些库，声音会由浏览器窗口代劳："; echo "$missing"; }
fi
