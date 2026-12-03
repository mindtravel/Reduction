#!/bin/sh
# Runs staff with the directory policy supplied by Reduction, in the background.
#
#   run-agent.sh start  <build|plan> <folder> <prompt>   prints: RUN <id>
#   run-agent.sh status <folder> <id>                    prints: STATE <running|done N|lost>, then the run's events,
#                                                        then a line "=====RESULT FILE=====" and what the agent
#                                                        wrote into its result file, if anything
#
# AGENT_ENGINE picks who does the work: opencode (the default) or claude (Claude Code).
# A run is ended after AGENT_TIMEOUT seconds when that is set; its exit code is then 124.
#
# Every run is given a folder of its own, ~/.reduction-result, to leave its final result in:
# result.md there is the second way a result comes back, beside what the agent prints.
# Pictures left in that folder (png, jpg, jpeg, webp, gif) come back with the result, to be
# looked at by whoever receives it: after the result file, for each picture, a line
# "=====IMAGE <name> <media type>=====" and the file in base64. At most 4 pictures of at
# most 3 MB each, in the order of their names; the rest are named on a line
# "=====IMAGE SKIPPED <name>=====" and not sent.
#   run-agent.sh stop   <folder> <id>                    prints: STOPPED
#
# AGENT_DIRECTORIES is the saved list of absolute or ~/ paths with read/write permissions.
# Only configured user directories and the selected private workspace are mounted.
# A plan run mounts all work directories read-only. The result directory stays writable.
#
# The one credential an agent can read is the one it runs on. For opencode that is the
# model key the phone sends with each start (AGENT_KEY), the phone's own DeepSeek key.
# Claude Code runs on this computer's own login: it is given its settings folder, with
# the records of other sessions in it hidden, and nothing else of the home directory.
set -eu

home=$HOME
model=${AGENT_MODEL:-deepseek/deepseek-flash}
limit=${AGENT_TIMEOUT:-}
engine=${AGENT_ENGINE:-opencode}
opencode=$home/.opencode/bin/opencode

say() { if [ "${prelaunch:-0}" = 1 ]; then printf 'NOT_STARTED '; fi; printf '%s\n' "$1"; exit 0; }

# Resolve <folder> without creating arbitrary host paths. Only a named private workspace may be created.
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
          [ "$cmd" != start ] || mkdir -p -- "$dir" || say "harness：无法创建工作目录"
          workspace=$dir ;;
      esac ;;
  esac
  if [ -d "$dir" ]; then
    resolved=$(cd -- "$dir" && pwd -P)
    [ "$cmd" != start ] || [ "$dir" = "$resolved" ] || say "harness：工作目录需要使用实际路径：$resolved"
    dir=$resolved
  elif [ "$cmd" = start ]; then
    say "harness：找不到工作目录：$dir"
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

mount_plan() {
  python3 - "$home" "$dir" "$workspace" "$agent" "$run" <<'PYMOUNT'
import json
import os
import sys
from pathlib import Path

home, workdir, workspace, agent, run = sys.argv[1:]
system = {"/usr", "/bin", "/sbin", "/lib", "/lib64", "/proc", "/dev", "/tmp", "/etc",
          "/sys", "/run", "/boot"}
private = {home + "/" + part for part in (
    ".opencode", ".claude", ".claude.json", ".config/opencode", ".cache/opencode",
    ".local/share/opencode", ".local/share/reduction", ".local/share/reduction-agents",
    ".config/reduction", ".local/lib/reduction", ".codex", ".reduction-result", "reduction-agents",
)}
for key in ("REDUCTION_DATA_DIR", "REDUCTION_CONFIG_DIR", "REDUCTION_TOOLS_DIR", "REDUCTION_CODEX_HOME"):
    if os.environ.get(key):
        private.add(os.path.realpath(os.environ[key]))
if os.environ.get("AGENT_ENGINE") == "claude":
    private.add(os.environ["REDUCTION_CLAUDE_ROOT"])

def within(path, parent):
    return path == parent or path.startswith(parent.rstrip("/") + "/")

try:
    entries = json.loads(os.environ.get("AGENT_DIRECTORIES", "[]"))
    rules = {}
    for entry in entries:
        raw = entry["path"]
        path = home + raw[1:] if raw.startswith("~/") else raw
        if (not path.startswith("/") or not path.isprintable()
                or os.path.normpath(path) != path or os.path.realpath(path) != path):
            raise ValueError(f"请填写目录的实际绝对路径：{raw!r}")
        if path in {"/mnt", "/media", "/var", "/opt"} or within(home, path) or any(
                within(path, reserved) or within(reserved, path) for reserved in system | private):
            raise ValueError(f"不能授权系统或应用内部目录：{raw}")
        if not os.path.isdir(path):
            raise ValueError(f"目录不存在：{raw}")
        if path in rules:
            raise ValueError(f"重复授权同一目录：{raw}")
        flag = entry.get("writable")
        if not isinstance(flag, bool):
            with (Path(run) / "mount-warnings.txt").open("a") as warnings:
                print(f"目录 {path} 缺少有效的 writable 标志，已按只读挂载。", file=warnings)
        rules[path] = agent == "build" and flag is True
        if rules[path] and ".git" in Path(path).parts:
            raise ValueError("Git 元数据不能授权写入")

    for raw in json.loads(os.environ.get("AGENT_EXCLUDED_DIRECTORIES", "[]")):
        other = os.path.realpath(os.path.expanduser(raw))
        if any(within(other, root) for root in rules):
            raise ValueError("目录别名与工作区下的独立授权重叠")
    if workspace:
        rules[workspace] = agent == "build"
    if workdir not in rules:
        raise ValueError(f"工作目录未获授权：{workdir}")

    mounts = dict(rules)
    for path in rules:
        parents = [str(parent) for parent in Path(path).parents]
        owner = next((parent for parent in parents if parent in rules), None)
        if owner:
            # Pin intermediate directories so a writable parent cannot rename one
            # and thereby expose the original directory below a read-only mount.
            for parent in parents[:parents.index(owner)]:
                mounts.setdefault(parent, rules[owner])

    for path, writable in list(mounts.items()):
        metadata = os.path.join(path, ".git")
        if writable and os.path.exists(metadata):
            mounts[metadata] = False
    for path, writable in sorted(mounts.items(), key=lambda entry: entry[0].count("/")):
        print("--bind" if writable else "--ro-bind", path, sep="\t")
except (ValueError, KeyError, TypeError, AttributeError) as exc:
    sys.exit(str(exc))
PYMOUNT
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
start)
  prelaunch=1
  agent=${1:?agent}
  locate "${2:?folder}"
  prompt=${3:?prompt}
  if [ -n "${AGENT_SKILL_GUIDE:-}" ]; then
    prompt="$prompt
$AGENT_SKILL_GUIDE"
  fi
  case "$agent" in build|plan) ;; *) say "harness：未知的 agent 类型 $agent" ;; esac
  case "$engine" in opencode|claude) ;; *) say "harness：未知的执行者 $engine" ;; esac
  command -v bwrap >/dev/null 2>&1 || say "harness：电脑上没有 bwrap，无法隔离运行"
  if [ "$engine" = claude ]; then
    claude=$(readlink -f "$(PATH="$home/.local/bin:$PATH" command -v claude 2>/dev/null || echo /nonexistent)")
    [ -x "$claude" ] || say "harness：这台电脑上找不到 Claude Code"
    [ -d "$home/.claude" ] || say "harness：这台电脑上的 Claude Code 还没有登录"
  else
    [ -x "$opencode" ] || say "harness：找不到 opencode"
    mkdir -p "$state/opencode"
    # The agent runs on the key the phone sent. Without one it falls back to this computer's.
    key=${AGENT_KEY:-}
    if [ -n "${AGENT_PLUGIN_CONFIG:-}" ]; then
      : # The selected plugin supplies its own endpoint and credentials.
    elif [ "$model" = dot/gpt-6.2-astra-dot ]; then
      : # The local Dot endpoint uses its own session.
    elif [ -n "$key" ]; then
      case "$key" in *[!A-Za-z0-9_-]*) say "harness：模型密钥格式无效" ;; esac
      ( umask 077; printf '{"deepseek":{"type":"api","key":"%s"}}\n' "$key" > "$state/opencode/auth.json" )
    else
      cp -p "$home/.local/share/opencode/auth.json" "$state/opencode/auth.json" 2>/dev/null \
        || say "harness：没有收到模型密钥，这台电脑的 opencode 也没有登录"
    fi
  fi

  id=${4:-}
  if [ -n "$id" ]; then
    case "$id" in *[!a-z0-9-]*) say "harness：尝试编号无效" ;; esac
    printf '%s\n' "$id" | grep -Eq '^attempt-[a-f0-9-]{36}$' || say "harness：尝试编号无效"
  else
    id=$(date +%Y%m%d-%H%M%S)-$$
  fi
  run=$state/runs/$id
  mkdir -p "$state/runs"
  mkdir -m 700 "$run" || { prelaunch=0; say "harness：执行编号已存在，禁止再次启动"; }
  mkdir "$run/result"
  default_catalog='{}'
  printf '%s\n' "${AGENT_SKILL_CATALOG:-$default_catalog}" > "$run/skills.json"
  date +%s > "$run/started"

  if [ "$engine" = claude ]; then
    REDUCTION_CLAUDE_ROOT=$(dirname "$(dirname "$claude")")
    export REDUCTION_CLAUDE_ROOT
  fi
  mounts=$(mount_plan 2>&1) || say "harness：$mounts"
  printf '%s\n' "$prompt" > "$run/prompt.txt"
  set -- \
    --clearenv --setenv HOME "$home" --setenv PATH /usr/local/bin:/usr/bin:/bin \
    --setenv LANG C.UTF-8 --setenv TERM dumb \
    --ro-bind /usr /usr --dev /dev --proc /proc --tmpfs /tmp \
    --ro-bind-try /etc/ssl/certs /etc/ssl/certs \
    --ro-bind-try /etc/resolv.conf /etc/resolv.conf --ro-bind-try /etc/hosts /etc/hosts \
    --ro-bind-try /etc/nsswitch.conf /etc/nsswitch.conf --ro-bind-try /etc/ld.so.cache /etc/ld.so.cache \
    --ro-bind-try /etc/passwd /etc/passwd --ro-bind-try /etc/group /etc/group \
    --ro-bind "$run/skills.json" "$home/.reduction-skills.json" \
    --bind "$run/result" "$home/.reduction-result" \
    --unshare-user --disable-userns --unshare-pid --unshare-ipc --die-with-parent --new-session
  for system_dir in /bin /sbin /lib /lib64; do
    if [ -L "$system_dir" ]; then
      set -- "$@" --symlink "$(readlink "$system_dir")" "$system_dir"
    elif [ -d "$system_dir" ]; then
      set -- "$@" --ro-bind "$system_dir" "$system_dir"
    fi
  done
  tab=$(printf '\t')
  while IFS="$tab" read -r binding path; do
    printf '%s\t%s\n' "$binding" "$path" >> "$run/mounts.log"
    set -- "$@" "$binding" "$path" "$path"
  done <<MOUNTS
$mounts
MOUNTS
  set -- "$@" --chdir "$dir"
  if [ -n "${AGENT_REQUIRED_TOOLS:-}" ]; then
    android_sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
    set -- "$@" --setenv ANDROID_HOME "$android_sdk" --setenv ANDROID_SERIAL "${AGENT_ANDROID_SERIAL:-}"
    if ! bwrap "$@" /bin/sh -ec '
      printf "%s\n" PROBE_STARTED
      IFS=,
      set -f
      for requested in $1; do
        case "$requested" in
          wsl|wsl:*)
            if ! uname -r | grep -qi microsoft; then
              printf "%s\n" EXECUTOR_ROUTE_UNAVAILABLE "$requested requires an existing WSL execution host"
              exit 1
            fi ;;
        esac
        case "${requested#wsl:}" in
          wsl) continue ;;
          git|node|java) binary=${requested#wsl:} ;;
          gradle) binary=javac ;;
          adb|android-device)
            binary=adb
            if [ -n "$ANDROID_HOME" ]; then binary="$ANDROID_HOME/platform-tools/adb"; fi ;;
          *) printf "%s\n" TOOL_UNAVAILABLE "$requested"; exit 1 ;;
        esac
        if ! command -v "$binary" >/dev/null || { [ "${requested#wsl:}" = gradle ] && [ ! -r ./gradlew ]; }; then
          printf "%s\n" TOOL_UNAVAILABLE "$requested is unavailable in the execution sandbox"
          exit 1
        fi
        case "${requested#wsl:}" in
          android-device)
            if ! state=$(timeout 8s "$binary" -s "$ANDROID_SERIAL" get-state 2>&1) || [ "$(printf "%s" "$state" | tr -d "\r")" != device ]; then
              printf "%s\n" ANDROID_DEVICE_NOT_READY "$ANDROID_SERIAL · $state"; exit 1
            fi
            if ! boot=$(timeout 8s "$binary" -s "$ANDROID_SERIAL" shell getprop sys.boot_completed 2>&1) || [ "$(printf "%s" "$boot" | tr -d "\r")" != 1 ]; then
              printf "%s\n" ANDROID_DEVICE_NOT_READY "$ANDROID_SERIAL · sys.boot_completed: $boot"; exit 1
            fi
            printf "ANDROID_DEVICE_READY %s\n" "$ANDROID_SERIAL" ;;
        esac
      done
    ' sh "$AGENT_REQUIRED_TOOLS" > "$run/capability-probe.log" 2>&1; then
      reason=$(grep -m1 -Ex 'EXECUTOR_ROUTE_UNAVAILABLE|TOOL_UNAVAILABLE|ANDROID_DEVICE_NOT_READY' "$run/capability-probe.log" || printf '%s' PREFLIGHT_UNAVAILABLE)
      say "$reason：$(tail -c 600 "$run/capability-probe.log")"
    fi
  fi
  if [ -n "${AGENT_OUTPUTS:-}" ]; then
    printf '%s\n' "$AGENT_OUTPUTS" > "$run/outputs"
    # Probe inside the final mount namespace. The requested files belong to this new attempt.
    bwrap "$@" /bin/sh -ec '
      set -C
      while IFS= read -r output; do
        name=${output#result/}
        case "$output" in result/*) ;; *) exit 2 ;; esac
        case "$name" in ""|.|..|*[!A-Za-z0-9._-]*) exit 2 ;; esac
        printf x > "$HOME/.reduction-result/$name"
        rm -- "$HOME/.reduction-result/$name"
      done
    ' < "$run/outputs" > "$run/output-probe.log" 2>&1 || say "OUTPUT_NOT_WRITABLE：$AGENT_OUTPUTS · $(tail -c 600 "$run/output-probe.log")"
  fi

  if [ "$engine" = claude ]; then
    # Claude Code itself, its settings and login, and nothing of what other sessions said.
    set -- "$@" --ro-bind "$(dirname "$(dirname "$claude")")" "$(dirname "$(dirname "$claude")")" --bind "$home/.claude" "$home/.claude" --tmpfs "$home/.claude/projects"
    [ -f "$home/.claude.json" ] && set -- "$@" --bind "$home/.claude.json" "$home/.claude.json"
    # Whatever this computer tells Claude Code through its environment goes with it; nothing else does.
    for name in $(env | sed -n 's/^\(ANTHROPIC_[A-Z0-9_]*\|CLAUDE_CODE_[A-Z0-9_]*\)=.*/\1/p'); do
      eval "value=\${$name}"
      set -- "$@" --setenv "$name" "$value"
    done
    # Auto mode: nobody is there to answer a prompt, so Claude Code's own safety check decides each
    # step, allowing ordinary work and refusing what looks dangerous. The walls around it hold either way.
    if [ -n "$limit" ]; then set -- "$@" timeout "$limit"; fi
    set -- "$@" "$claude" -p --output-format stream-json --verbose --permission-mode auto
    input=$run/prompt.txt
  else
    if [ "$model" = dot/gpt-6.2-astra-dot ]; then
      if [ -x "$home/.cache/opencode/bin/rg" ]; then
        set -- "$@" --ro-bind "$home/.cache/opencode/bin/rg" /run/reduction-tools/rg --setenv PATH /run/reduction-tools:/usr/local/bin:/usr/bin:/bin
      fi
      set -- "$@" --ro-bind "$home/.opencode" "$home/.opencode" --dir "$home/.config" --setenv XDG_DATA_HOME /tmp/data --setenv XDG_CACHE_HOME /tmp/cache
    else
    set -- "$@" --ro-bind "$home/.opencode" "$home/.opencode" --bind "$state/opencode" "$home/.local/share/opencode"
    [ -d "$home/.config/opencode" ] && set -- "$@" --ro-bind "$home/.config/opencode" "$home/.config/opencode"
    host_cache=$home/.cache/opencode
    run_cache=$run/opencode-cache
    mkdir -m 700 -- "$run_cache" || say "harness：无法创建本次执行的 OpenCode 缓存"
    if [ -d "$host_cache" ]; then
      cp -a --reflink=auto -- "$host_cache/." "$run_cache/" || say "harness：无法复制 OpenCode 离线缓存"
      chmod 700 -- "$run_cache" || say "harness：无法设置本次缓存权限"
    fi
    set -- "$@" --bind "$run_cache" "$host_cache"
    fi
    if [ -n "${AGENT_PLUGIN_CONFIG:-}" ]; then
      model_config=$(mktemp) || say "harness：无法为模型配置分配临时文件"
      printf '%s' "$AGENT_PLUGIN_CONFIG" > "$model_config"
      unset AGENT_PLUGIN_CONFIG
      set -- "$@" --ro-bind "$model_config" /tmp/reduction-model.json --setenv OPENCODE_CONFIG /tmp/reduction-model.json
    fi
    if [ -n "$limit" ]; then set -- "$@" timeout "$limit"; fi
    set -- "$@" "$opencode" run --format json --model "$model" --agent "$agent" --auto --dir "$dir" "$prompt"
    input=/dev/null
  fi

  # The staff publishes its PID only after systemd has placed it outside the desktop unit.
  staff='
    out=$1; input=$2; config=$3; shift 3
    echo $$ > "$out/pid.tmp" && mv "$out/pid.tmp" "$out/pid"
    started=$(cat "$out/started" 2>/dev/null || date +%s)
    "$@" > "$out/events.jsonl" 2> "$out/stderr" < "$input"
    code=$?
    if [ -n "$config" ]; then rm -f -- "$config"; fi
    echo $(( $(date +%s) - started )) > "$out/seconds"
    echo $code > "$out/exit.tmp" && mv "$out/exit.tmp" "$out/exit"
  '
  set -- bwrap "$@"
  if [ "$model" = dot/gpt-6.2-astra-dot ]; then
    cat > "$run/dot.py" <<'PYDOT'
# The sandbox reaches Windows loopback through a per-run, model-pinned relay.
import http.server
import os
import json
import secrets
import subprocess
import sys
import threading

model = "gpt-6.2-astra-dot"
route = "/" + secrets.token_hex(24)
class Relay(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        if self.path != route + "/chat/completions":
            return self.send_error(404)
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if request.get("model") != model:
            return self.send_error(400, "Only Dot Astra is enabled")
        inputs = []
        for msg in request["messages"]:
            role = msg["role"]
            if role == "tool":
                inputs.append(dict(type="function_call_output", call_id=msg["tool_call_id"], output=msg["content"]))
                continue
            content = msg.get("content")
            if isinstance(content, list):
                parts = []
                for part in content:
                    if part["type"] == "text":
                        parts.append(dict(type="output_text" if role == "assistant" else "input_text", text=part["text"]))
                    elif part["type"] == "image_url":
                        parts.append(dict(type="input_image", image_url=part["image_url"]["url"]))
                    else:
                        return self.send_error(400, "Unsupported message part")
                content = parts
            if content:
                inputs.append(dict(role=role, content=content))
            for call in msg.get("tool_calls", []):
                inputs.append(dict(type="function_call", call_id=call["id"], **call["function"]))
        body = dict(model=model, stream=True, input=inputs, tools=[
            dict(type="function", **tool["function"]) for tool in request.get("tools", [])])
        endpoint = os.environ.get("REDUCTION_DOT_RESPONSES_URL")
        curl = "curl" if endpoint else "/mnt/c/Windows/System32/curl.exe"
        client = subprocess.run([curl, "--silent", "--show-error",
                "--fail-with-body", "--max-time", "180", "--noproxy", "*",
                "-H", "Content-Type: application/json", "--data-binary", "@-",
                endpoint or "http://127.0.0.1:8788/v1/responses"], input=json.dumps(body).encode(), capture_output=True)
        def relay_error(detail):
            self.send_response(502)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.end_headers()
            self.wfile.write(detail)
        if client.returncode:
            detail = f"Dot transport failed (curl exit {client.returncode})".encode()
            relay_error(b"\n".join(filter(None, [detail, client.stderr, client.stdout])))
            return
        response = None
        for line in client.stdout.splitlines():
            if line.startswith(b"data:") and line[5:].strip() != b"[DONE]":
                event = json.loads(line[5:])
                if event["type"] == "response.completed":
                    response = event["response"]
                elif event["type"] in ("error", "response.failed", "response.incomplete"):
                    self.send_response(502)
                    self.end_headers()
                    self.wfile.write(line[5:].strip())
                    return
        if response is None:
            relay_error(b"Dot response stream did not complete\n" + client.stdout)
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        def emit(delta, finish=None):
            chunk = dict(id=response["id"], object="chat.completion.chunk", created=response.get("created_at",0),
                         model=model, choices=[dict(index=0,delta=delta,finish_reason=finish)])
            self.wfile.write(("data: " + json.dumps(chunk) + "\n\n").encode())
        emit(dict(role="assistant"))
        count = 0
        for item in response["output"]:
            if item["type"] == "function_call":
                emit(dict(tool_calls=[dict(index=count,id=item["call_id"],type="function",
                          function=dict(name=item["name"],arguments=item["arguments"]))]))
                count += 1
            elif item["type"] == "message":
                for part in item["content"]:
                    if part.get("type") == "output_text":
                        emit(dict(content=part["text"]))
        emit({}, "tool_calls" if count else "stop")
        self.wfile.write(b"data: [DONE]\n\n")

server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Relay)
threading.Thread(target=server.serve_forever, daemon=True).start()
url = f"http://127.0.0.1:{server.server_port}{route}"
config = {"enabled_providers":["dot"], "model":"dot/"+model, "small_model":"dot/"+model,
          "provider":{"dot":{"npm":"@ai-sdk/openai-compatible","options":{"baseURL":url,"apiKey":"local"},
                                "models":{model:{"name":"Dot Astra"}}}}}
sys.exit(subprocess.call([sys.argv[1], *sys.argv[2:sys.argv.index("--chdir")],
                          "--setenv", "OPENCODE_CONFIG_CONTENT", json.dumps(config),
                          *sys.argv[sys.argv.index("--chdir"):]]))
PYDOT
    set -- python3 "$run/dot.py" "$@"
  fi
  set -- sh -c "$staff" sh "$run" "$input" "${model_config:-}" "$@"
  prelaunch=0
  if [ "${REDUCTION_AGENT_SYSTEMD:-0}" = 1 ]; then
    unit="reduction-agent-$id.scope"
    printf '%s\n' "$unit" > "$run/unit"
    set -- systemd-run --user --scope --expand-environment=no --collect --quiet --unit="$unit" -- "$@"
  fi
  nohup setsid "$@" </dev/null >/dev/null 2>&1 &
  launcher=$!
  while [ ! -s "$run/pid" ]; do
    kill -0 "$launcher" 2>/dev/null || say "harness：任务执行器启动失败，请检查执行主机的用户服务"
    sleep 0.05
  done
  printf 'RUN %s\n' "$id"
  ;;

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
  say "harness：未知命令 $cmd"
  ;;
esac
