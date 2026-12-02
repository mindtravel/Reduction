#!/bin/sh
# Read or stop runs recorded by the retired shell executor.
# status emits the existing STATE, EVENT64, artifact, and image receipt protocol.
# stop confirms an existing run has stopped, and changes reports its read-only diff.
set -eu

home=$HOME
say() { printf '%s\n' "$1"; exit 0; }

# Preserve both record locations without creating workspace directories.
locate() {
  dir=$1
  case "$dir" in "~/"*) dir=$home/${dir#"~/"} ;; esac
  case "$dir" in /*) ;; *) say "harness：工作目录需要绝对路径或 ~/ 路径" ;; esac
  workspace=
  case "$dir" in
    "$home"/reduction-agents/*)
      leaf=${dir#"$home"/reduction-agents/}
      case "$leaf" in
        ''|.*|*[!A-Za-z0-9._-]*) ;;
        *)
          [ ! -L "$home/reduction-agents" ] && [ ! -L "$dir" ] || say "harness：独立工作目录不能是符号链接"
          workspace=$dir ;;
      esac ;;
  esac
  if [ -d "$dir" ]; then
    resolved=$(cd -- "$dir" && pwd -P)
    dir=$resolved
  fi
  # Preserve the location of the records of existing runs.
  name=$(printf '%s' "${dir#"$home"/}" | tr -c 'A-Za-z0-9._-' '_')
  state=$home/.local/share/reduction-agents/$name
  legacy_state=$state
  if [ -z "$workspace" ]; then
    digest=$(printf '%s' "$dir" | sha256sum)
    state=$home/.local/share/reduction-agents/by-path/${digest%% *}
  fi
}

registered() {
  [ -n "$1" ] && [ -d "$1" ] || return 1
  self=$(readlink -f "$dir/.git")
  for entry in "$1"/worktrees/*/gitdir; do
    [ -f "$entry" ] && [ "$(readlink -f "$(cat "$entry")")" = "$self" ] && return 0
  done
  tree=$(git config --file "$1/config" --get core.worktree 2>/dev/null || true)
  [ -n "$tree" ] || return 1
  case "$tree" in /*) ;; *) tree=$1/$tree ;; esac
  [ "$(readlink -f "$tree")" = "$dir" ]
}

exit_status() {
  code=$(cat "$run/exit")
  if [ -f "$run/stop-confirmed" ]; then
    printf 'STATE cancelled\n'
    return
  fi
  case "$code" in
    130|137|143) printf 'STATE interrupted %s\nharness：执行器返回中断退出码 %s。\n' "$code" "$code" ;;
    *) printf 'STATE done %s\n' "$code" ;;
  esac
}

run_dir() {
  case "$1" in
    *[!A-Za-z0-9-]*|'') say "harness：运行编号无效" ;;
  esac
  run=$state/runs/$1
  [ -d "$run" ] || run=$legacy_state/runs/$1
  [ -d "$run" ] || say "STATE unknown"
}

cmd=${1:?command}
shift

case "$cmd" in
changes)
  # The folder's .git is the agent's to write, and git runs what its config names (fsmonitor, filters,
  # diff drivers) while it compares. So the comparison is made where such a program can do no harm:
  # nothing writable, no network, no home directory; what it prints is all that comes back.
  locate "${1:?folder}"
  command -v bwrap >/dev/null 2>&1 || exit 0
  common=
  [ -f "$dir/.git" ] && common=$(git -C "$dir" rev-parse --path-format=absolute --git-common-dir 2>/dev/null || true)
  registered "$common" || common=
  set -- --clearenv --setenv HOME /tmp --setenv PATH /usr/bin:/bin --setenv GIT_CONFIG_NOSYSTEM 1 \
    --ro-bind /usr /usr --dev /dev --proc /proc --tmpfs /tmp --unshare-all --unshare-user --disable-userns --die-with-parent --new-session
  for system_dir in /bin /sbin /lib /lib64; do
    if [ -L "$system_dir" ]; then
      set -- "$@" --symlink "$(readlink "$system_dir")" "$system_dir"
    elif [ -d "$system_dir" ]; then
      set -- "$@" --ro-bind "$system_dir" "$system_dir"
    fi
  done
  set -- "$@" --ro-bind "$dir" "$dir"
  [ -z "$common" ] || set -- "$@" --ro-bind "$common" "$common"
  bwrap "$@" --chdir "$dir" git -c core.fsmonitor=false -c core.hooksPath=/dev/null \
    --no-pager diff --stat --no-ext-diff --no-textconv 2>/dev/null || true
  ;;

status)
  locate "${1:?folder}"
  run_dir "${2:?id}"
  active=0
  pid=$(cat "$run/pid" 2>/dev/null || true)
  if [ -f "$run/stop-confirmed" ]; then
    printf 'STATE cancelled\n'
  elif [ -f "$run/exit" ]; then
    exit_status
  elif [ -z "$pid" ]; then
    say "STATE unknown"
  elif [ -d "/proc/$pid" ] && [ ! -r "/proc/$pid/cmdline" ]; then
    say "STATE unknown"
  elif [ -r "/proc/$pid/cmdline" ] && tr '\000' '\n' < "/proc/$pid/cmdline" | grep -Fxq -- "$run"; then
    active=1
    printf 'STATE running\n'
  elif [ -f "$run/exit" ]; then
    exit_status
  else
    printf 'STATE interrupted\nharness：执行主机上的任务记录存在，原执行进程已退出，没有退出回执。\n'
  fi
  [ -f "$run/seconds" ] && printf 'TIME %s seconds\n' "$(cat "$run/seconds")"
  if [ -f "$run/events.jsonl" ]; then
    python3 - "$run" "$active" <<'PYFRAMES'
import base64, pathlib, sys
run = pathlib.Path(sys.argv[1])
terminal = sys.argv[2] == "0"
with (run / "events.jsonl").open("rb") as events:
    for seq, line in enumerate(events, 1):
        if not terminal and not line.endswith(b"\n"):
            break
        print("EVENT64", seq, base64.b64encode(line.removesuffix(b"\n")).decode("ascii"))
PYFRAMES
  fi
  if [ -s "$run/stderr" ]; then
    printf '\nSTDERR64 '
    base64 -w 0 "$run/stderr"
    printf '\n'
  fi
  if [ -s "$run/mount-warnings.txt" ]; then
    sed 's/^/MOUNT_WARNING /' "$run/mount-warnings.txt"
  fi
  if [ -f "$run/exit" ] && [ -f "$run/outputs" ]; then
    while IFS= read -r output; do
      name=${output#result/}
      case "$name" in ""|.|..|*[!A-Za-z0-9._-]*) continue ;; esac
      artifact="$run/result/$name"
      if [ -f "$artifact" ] && [ ! -L "$artifact" ]; then
        digest=$(sha256sum < "$artifact") || continue
        printf '\nARTIFACT %s %s\n' "${digest%% *}" "$output"
      fi
    done < "$run/outputs"
  fi
  if [ -f "$run/result/result.md" ] && [ ! -L "$run/result/result.md" ]; then
    printf '\n=====RESULT FILE=====\n'
    cat "$run/result/result.md"
  fi
  # Pictures are handed over once the run is over, not while it may still be drawing them.
  if [ -f "$run/exit" ]; then
    sent=0
    for picture in "$run/result"/*; do
      [ -f "$picture" ] && [ ! -L "$picture" ] || continue
      name=$(basename "$picture")
      case "$name" in *[!A-Za-z0-9._-]*) continue ;; esac
      case "$name" in
        *.png|*.PNG) kind=image/png ;;
        *.jpg|*.jpeg|*.JPG|*.JPEG) kind=image/jpeg ;;
        *.webp|*.WEBP) kind=image/webp ;;
        *.gif|*.GIF) kind=image/gif ;;
        *) continue ;;
      esac
      if [ "$sent" -ge 4 ] || [ "$(wc -c < "$picture")" -gt 3145728 ]; then
        printf '\n=====IMAGE SKIPPED %s=====\n' "$name"
        continue
      fi
      sent=$((sent + 1))
      printf '\n=====IMAGE %s %s=====\n' "$name" "$kind"
      base64 -w 0 "$picture"
    done
  fi
  ;;

stop)
  locate "${1:?folder}"
  run_dir "${2:?id}"
  [ ! -f "$run/exit" ] || say "ALREADY_ENDED"
  if [ -f "$run/unit" ]; then
    unit="reduction-agent-$2.scope"
    systemctl --user stop "$unit" || say "停止未确认：任务单元停止失败"
  else
    pid=$(cat "$run/pid" 2>/dev/null || echo 0)
    [ "$pid" -gt 1 ] && [ -r "/proc/$pid/cmdline" ] && tr '\000' '\n' < "/proc/$pid/cmdline" | grep -Fxq -- "$run" || say "停止未确认：无法确认进程身份"
    /bin/kill -TERM -- "-$pid" || say "停止未确认：未能发送信号"
    for attempt in $(seq 1 50); do
      live=$(ps -eo pgid=,stat= | awk -v group="$pid" '$1 == group && $2 !~ /^Z/ {print $1}')
      [ -n "$live" ] || break
      sleep 0.1
    done
    [ -z "$live" ] || say "停止未确认：进程仍在运行"
  fi
  if [ -f "$run/exit" ]; then
    case "$(cat "$run/exit")" in 130|137|143) ;; *) say "ALREADY_ENDED" ;; esac
  fi
  touch "$run/stop-confirmed"
  if [ ! -f "$run/exit" ]; then
    echo 143 > "$run/stop-exit.tmp" && mv "$run/stop-exit.tmp" "$run/exit"
  fi
  printf 'STOPPED\n'
  ;;

*)
  printf 'harness：旧执行器只支持 status、stop 或 changes。\n' >&2
  exit 2
  ;;
esac
