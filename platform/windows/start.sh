#!/usr/bin/env bash
# All launchers start the same user service. Only its ExecStart runs the JVM.
set -eu
HERE="$(cd "$(dirname "$0")" && pwd)"
checkout="$(cd "$HERE/../.." && pwd)"
PORT=8780
unit=reduction-desktop.service
if [ "${1:-}" != --serve ]; then
  case "${1:-start}" in start|restart) action=${1:-start} ;; *) exit 2 ;; esac
  # Persist path overrides for the service manager, which has its own environment.
  unitdir="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
  changed=0
  mkdir -p "$unitdir"
  for name in REDUCTION_CONFIG_DIR REDUCTION_DATA_DIR REDUCTION_TOOLS_DIR REDUCTION_AUDIO_DIR REDUCTION_CARD_READERS_DIR; do
    [[ -v $name ]] || continue
    value=${!name}
    if [[ -n $value && $value != /* || $value == *$'\n'* || $value == *$'\r'* ]]; then
      echo "$name requires an absolute, single-line path" >&2
      exit 2
    fi
    dropins="$unitdir/$unit.d"
    mkdir -p "$dropins"
    entry="$dropins/50-$name.conf"
    tmp=$(mktemp "$dropins/.path-XXXXXX")
    trap 'rm -f "$tmp"' EXIT
    # systemd expands percent specifiers; backslash and double quote delimit quoted values.
    escaped=$(printf '%s' "$value" | sed -e 's/\\/\\\\/g' -e 's/"/\\"/g' -e 's/%/%%/g')
    printf '[Service]\nEnvironment="%s=%s"\n' "$name" "$escaped" > "$tmp"
    if cmp -s "$tmp" "$entry"; then rm -f "$tmp"; else mv "$tmp" "$entry"; changed=1; fi
  done
  tmp=$(mktemp "$unitdir/.reduction-unit-XXXXXX")
  trap 'rm -f "$tmp"' EXIT
  cat > "$tmp" <<UNIT
[Unit]
Description=Reduction Linux desktop backend
[Service]
ExecStart="$HERE/start.sh" --serve
Restart=on-failure
RestartPreventExitStatus=2
RestartSec=3
[Install]
WantedBy=default.target
UNIT
  if ! cmp -s "$tmp" "$unitdir/$unit"; then
    mv "$tmp" "$unitdir/$unit"
    changed=1
  fi
  if (( changed )); then
    systemctl --user daemon-reload
    if systemctl --user is-active --quiet "$unit"; then action=restart; fi
  fi
  systemctl --user enable "$unit" --quiet
  systemctl --user "$action" "$unit"
  exit
fi
DATA="${REDUCTION_DATA_DIR:-$HOME/.local/share/reduction}"
[[ $DATA == /* ]] || { echo "REDUCTION_DATA_DIR requires an absolute path" >&2; exit 2; }
CONFIG="${REDUCTION_CONFIG_DIR:-$HOME/.config/reduction}"
[[ $CONFIG == /* ]] || { echo "REDUCTION_CONFIG_DIR requires an absolute path" >&2; exit 2; }
locations=("$(realpath -m -- "$checkout")" "$(realpath -m -- "$DATA")" "$(realpath -m -- "$CONFIG")")
for i in 0 1 2; do
  for j in 0 1 2; do
    if [[ $i != "$j" && "${locations[i]%/}/" == "${locations[j]%/}/"* ]]; then
      echo "Program resources, settings and user data need separate directories." >&2
      exit 2
    fi
  done
done
mkdir -p "$DATA/logs"
if [[ -f "$DATA/desktop.log" && ! -e "$DATA/logs/desktop.log" ]]; then
  mv -n -- "$DATA/desktop.log" "$DATA/logs/desktop.log"
fi
. "$checkout/dev/build/env.sh"
export PULSE_SERVER="${PULSE_SERVER:-unix:/mnt/wslg/PulseServer}"

# Right after login the sound system may not be up yet; the service looks for it once, at its start.
for _ in $(seq 1 60); do [ -S /mnt/wslg/PulseServer ] && break; sleep 0.5; done
export REDUCTION_AGENT_SYSTEMD=1
export REDUCTION_ROOT="$ROOT"
# installDist may replace ZIP entries in place. Give this JVM its own immutable classpath.
runtime=$(mktemp -d) || exit 1
trap 'rm -rf -- "$runtime"' EXIT
distribution="${REDUCTION_DESKTOP_DIST:-$HERE/build/install/reduction}"
cp -R --reflink=auto "$distribution/." "$runtime/" || exit 1
"$runtime/bin/reduction" "$PORT" >> "$DATA/logs/desktop.log" 2>&1
