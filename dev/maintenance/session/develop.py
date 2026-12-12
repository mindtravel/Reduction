"""Run Codex on selected Reduction sources using the local operating system.

Reads one JSON object on stdin: {"prompt": str, "project": str?, "files": [str]?}.
Writes one JSON object on stdout and keeps the session, events, result and patch in a job
directory it names.
"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

root = Path(__file__).resolve().parents[3]
try:
    request = json.load(sys.stdin)
except ValueError as error:
    sys.exit(json.dumps({"ok": False, "code": "bad_request", "detail": f"请求不是 JSON：{error}"}, ensure_ascii=False))
prompt = request.get("prompt")
config_path = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "reduction" / "development.json"
projects = {"Reduction": {"root": str(root)}}
default = "Reduction"
if config_path.exists():
    try:
        config = json.loads(config_path.read_text())
        projects.update(config.get("projects", {}))
        default = config.get("default", default)
    except (ValueError, OSError, TypeError, AttributeError) as error:
        sys.exit(json.dumps({"ok": False, "code": "bad_config", "detail": f"{config_path} 配置无效：{error}"}, ensure_ascii=False))
project = request.get("project") or default
if project not in projects:
    sys.exit(json.dumps({"ok": False, "code": "unknown_project", "detail": "可用项目：" + "、".join(projects)}, ensure_ascii=False))
settings = projects[project]
if not isinstance(settings, dict) or not isinstance(settings.get("root"), str):
    sys.exit(json.dumps({"ok": False, "code": "missing_root", "detail": f"请在 {config_path} 设置项目 {project} 的 root"}, ensure_ascii=False))
root = Path(settings["root"]).expanduser()
if not root.is_absolute() or not root.is_dir():
    sys.exit(json.dumps({"ok": False, "code": "invalid_root", "detail": f"请在 {config_path} 为 {project} 设置有效的仓库绝对路径"}, ensure_ascii=False))
root = root.resolve()
if not isinstance(prompt, str) or not prompt.strip():
    sys.exit(json.dumps({"ok": False, "code": "missing_task", "detail": "请提供开发任务"}, ensure_ascii=False))
prompt = prompt.replace("DEVELOP_FULL_TREE", "").strip()


def find_codex():
    candidates = []
    if os.environ.get("CODEX_BIN"):
        candidates.append(os.environ["CODEX_BIN"])
    native_name = "codex.exe" if os.name == "nt" else "codex"
    found = shutil.which(native_name)
    if found:
        candidates.append(found)
    if os.name == "nt" and os.environ.get("LOCALAPPDATA"):
        installed = Path(os.environ["LOCALAPPDATA"]) / "OpenAI/Codex/bin"
        candidates.extend(str(path) for path in sorted(installed.glob("*/codex.exe"), key=lambda p: p.stat().st_mtime, reverse=True))
    seen = set()
    for path in candidates:
        if path in seen or not Path(path).is_file():
            continue
        seen.add(path)
        probe = subprocess.run([path, "--version"], capture_output=True, text=True, timeout=30)
        if probe.returncode == 0:
            return path, (probe.stdout + probe.stderr).strip()
    return None, ""


codex_bin, codex_version = find_codex()
if not codex_bin:
    sys.exit(json.dumps({"ok": False, "code": "codex_missing",
                         "detail": "找不到可运行的 Codex CLI（已查 CODEX_BIN、Windows Codex 安装目录和 PATH）",
                         "checked": ["CODEX_BIN", "PATH"] + (["LOCALAPPDATA/OpenAI/Codex/bin"] if os.name == "nt" else [])}, ensure_ascii=False))
is_windows = os.name == "nt"


def check_login():
    """A clear error before a job is made, instead of a timeout with nothing to go on."""
    try:
        status = subprocess.run([codex_bin, "login", "status"], capture_output=True, text=True, timeout=30)
    except (OSError, subprocess.TimeoutExpired):
        return None
    text = (status.stdout + status.stderr).strip()
    if "not logged in" in text.lower():
        return {"ok": False, "code": "codex_not_logged_in",
                "detail": "Codex 未登录；先在有界面的 Codex 客户端完成登录，再重试", "codex": codex_bin,
                "status": text}
    return None


login_error = check_login()
if login_error:
    print(json.dumps(login_error, ensure_ascii=False))
    sys.exit(1)

mode = settings.get("sourceMode", "files")
full_tree = os.environ.get("DEVELOP_FULL_TREE") == "1" or "DEVELOP_FULL_TREE" in prompt
if full_tree:
    mode = "tracked"
if mode == "tracked":
    # Current working copies of tracked files, plus new files that Git would keep.
    names = []
    for extra in (["--cached"], ["--others", "--exclude-standard"]):
        listing = subprocess.check_output(["git", "-C", str(root), "ls-files", "-z", *extra])
        names += [os.fsdecode(entry) for entry in listing.split(b"\0") if entry]
    files = []
    for name in names:
        path = root / name
        if path.is_file() and path.resolve() == path:
            files.append(name)
    if not files:
        print(json.dumps({"ok": False, "code": "no_sources", "detail": f"{project} 没有可用的 Git 源码"}, ensure_ascii=False))
        sys.exit(1)
elif mode == "files":
    files = request.get("files") or settings.get("files", [])
    if not files:
        # The whole working tree is the safe default: a refactor touches more than one or two files.
        listing = subprocess.check_output(["git", "-C", str(root), "ls-files", "-z", "--cached"])
        files = [os.fsdecode(entry) for entry in listing.split(b"\0") if entry]
    if not isinstance(prompt, str) or not prompt.strip() or not isinstance(files, list) or not 1 <= len(files) <= 4096:
        print(json.dumps({"ok": False, "code": "bad_files", "detail": "请提供开发任务和源码路径"}, ensure_ascii=False))
        sys.exit(1)
    for name in files:
        relative = Path(name)
        src = root / relative
        if relative.is_absolute() or not relative.parts or src.resolve() != src:
            print(json.dumps({"ok": False, "code": "bad_path", "detail": f"{name}：请使用仓库相对路径"}, ensure_ascii=False))
            sys.exit(1)
        workflow = relative.parts[:2] == (".github", "workflows") and relative.suffix in {".yml", ".yaml"}
        if any(part.startswith(".") for part in relative.parts[(1 if workflow else 0):]):
            print(json.dumps({"ok": False, "code": "hidden_path", "detail": f"{name}：该隐藏路径不能作为源码输入"}, ensure_ascii=False))
            sys.exit(1)
        if not workflow and relative.suffix not in {".js", ".mjs", ".kt", ".kts", ".css", ".html", ".md", ".py", ".cs", ".sh"}:
            print(json.dumps({"ok": False, "code": "bad_type", "detail": f"{name}：不支持该文件类型"}, ensure_ascii=False))
            sys.exit(1)
        if not src.is_file():
            print(json.dumps({"ok": False, "code": "missing_file", "detail": f"{name}：当前仓库没有这个文件。新增文件请写入 prompt，files 只填已有的相关源码"}, ensure_ascii=False))
            sys.exit(1)
        if subprocess.run(["git", "-C", str(root), "ls-files", "--error-unmatch", "--", name], capture_output=True).returncode:
            print(json.dumps({"ok": False, "code": "untracked_file", "detail": f"{name}：请选择 Git 已跟踪的源码"}, ensure_ascii=False))
            sys.exit(1)
else:
    print(json.dumps({"ok": False, "code": "bad_mode", "detail": f"{config_path} 的 sourceMode 应为 tracked 或 files"}, ensure_ascii=False))
    sys.exit(1)

base_setting = os.environ.get("DEVELOP_BASE")
base = Path(base_setting).expanduser() if base_setting else Path.home() / ".local/share/reduction/development"
base.mkdir(parents=True, exist_ok=True)
job = Path(tempfile.mkdtemp(prefix="job-", dir=base))
(job / "task.txt").write_text(prompt)
work = job / "work"
work.mkdir()
def git(*args):
    return subprocess.run(["git", "-C", str(work), *args], check=True, stdout=subprocess.PIPE).stdout
git("init", "-q")
copied = 0
for name in files:
    relative = Path(name)
    src = root / relative
    dest = work / relative
    dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(src, dest)
    copied += 1
git("add", "-f", "--", ".")
git("-c", "user.name=Reduction", "-c", "user.email=local@localhost", "-c", "commit.gpgsign=false", "commit", "-qm", "source snapshot")
result = job / "result.txt"
model_args = ["-c", 'model_provider="dots"', "-m", "gpt-6.2-astra-dot"] if request.get("astraOnly") is True else []
cmd = [codex_bin, "exec", *model_args, "--json", "--sandbox", "workspace-write", "--skip-git-repo-check", "--cd", str(work), "-o", str(result), "-"]
configured_timeout = os.environ.get("DEVELOP_TIMEOUT")
timeout = float(configured_timeout) if configured_timeout else None
started = time.monotonic()
environment = os.environ.copy()
# The Windows CLI must use its own %USERPROFILE%\.codex, not a WSL CODEX_HOME.
if is_windows:
    environment.pop("CODEX_HOME", None)
try:
    with (job / "events.jsonl").open("wb") as events, (job / "stderr.log").open("wb") as errors:
        run = subprocess.run(cmd, input=("在当前源码副本完成任务，实际编辑文件；保留 Git 基线，不提交或发布。\n" + prompt).encode(),
                             cwd=work, stdout=events, stderr=errors, timeout=timeout, env=environment)
except subprocess.TimeoutExpired:
    (job / "meta.json").write_text(json.dumps({"codex": codex_bin, "version": codex_version, "timeout": timeout}, ensure_ascii=False))
    print(json.dumps({"ok": False, "code": "codex_timeout", "detail": f"Codex 超过 {timeout} 秒未结束", "job": str(job)}, ensure_ascii=False))
    sys.exit(1)
elapsed = time.monotonic() - started
(job / "meta.json").write_text(json.dumps({"codex": codex_bin, "version": codex_version, "seconds": round(elapsed, 1),
                                           "returncode": run.returncode, "copied": copied, "mode": mode}, ensure_ascii=False))
print(f"codex 运行 {elapsed:.1f}s，退出 {run.returncode}", file=sys.stderr)
git("add", "-N", "--", ".")
patch = git("diff", "--no-ext-diff", "HEAD", "--")
(job / "change.patch").write_bytes(patch)

event_text = (job / "events.jsonl").read_text(errors="replace")
session = None
started_seen = False
completed_seen = False
messages = []
for line in event_text.splitlines():
    try:
        event = json.loads(line)
    except ValueError:
        continue
    kind = event.get("type")
    if kind == "thread.started":
        started_seen = True
        session = event.get("thread_id") or session
    elif kind == "turn.completed":
        completed_seen = True
        if isinstance(event.get("result"), str) and event["result"].strip():
            messages.append(event["result"])
    elif kind == "item.completed":
        item = event.get("item") or {}
        if item.get("type") == "agent_message" and isinstance(item.get("text"), str):
            messages.append(item["text"])
        if item.get("type") in ("file_change", "command_execution") and item.get("status") in ("completed", "failed"):
            pass
if not result.exists() and messages:
    result.write_text("\n".join(messages))
final = result.read_text() if result.exists() else ""
ok = run.returncode == 0 and (completed_seen or bool(final.strip()))
payload = {
    "ok": ok,
    "started": started_seen,
    "completed": ok,
    "session": session,
    "result": final,
    "patch": str(job / "change.patch"),
    "changed": bool(patch.strip()),
    "job": str(job),
    "codex": codex_bin,
    "codexVersion": codex_version,
    "seconds": round(elapsed, 1),
    "returncode": run.returncode,
}
if not ok:
    payload["code"] = "codex_failed"
    payload["detail"] = (job / "stderr.log").read_text(errors="replace")[-1600:] or final[-1600:]
print(json.dumps(payload, ensure_ascii=False))
sys.exit(0 if ok else 1)
