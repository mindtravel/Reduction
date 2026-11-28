"""Check normal sandbox operations with local fixtures. Run on Linux with Bubblewrap."""
import json
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import time

LAUNCHER = next(parent for parent in Path(__file__).resolve().parents if (parent / 'settings.gradle.kts').is_file()) / "dev/fixtures/harness/legacy-run-agent.sh"
MOUNT_PROBE = """#!/bin/sh
set -eu
while read -r mid parent dev root mount flags rest; do
    if [ "$mount" = "$PWD" ]; then printf '%s\\n' "$flags"; fi
done < /proc/self/mountinfo > "$HOME/.reduction-result/mount-proof"
"""
CACHE_PROBE = """test "$(cat "$HOME/.cache/opencode/offline-dependency")" = cached
printf probe > "$HOME/.cache/opencode/run-marker"
"""


def executable(path, source):
    path.parent.mkdir(parents=True)
    path.write_text(source)
    path.chmod(0o755)


def launch(env, *arguments):
    return subprocess.check_output(
        ["sh", str(LAUNCHER), *map(str, arguments)], env=env, text=True, timeout=15
    ).strip()


with TemporaryDirectory(dir="/var/tmp") as temp:
    base = Path(temp)
    home = base / "home"
    project = base / "project"
    project.mkdir()
    cache = home / ".cache/opencode"
    cache.mkdir(parents=True)
    (cache / "offline-dependency").write_text("cached")
    executable(home / ".opencode/bin/opencode", MOUNT_PROBE + CACHE_PROBE)
    claude = home / ".tools/claude/current/bin/claude"
    executable(claude, MOUNT_PROBE)
    shim = home / ".local/bin/claude"
    shim.parent.mkdir(parents=True)
    shim.symlink_to(claude)
    (home / ".claude").mkdir()
    env = dict(os.environ, HOME=str(home), AGENT_KEY="fixture",
               AGENT_DIRECTORIES=json.dumps([{"path": str(project), "writable": True}]))

    # Model an I/O failure in the temporary offline cache. Do not start the staff
    # with a partial dependency set. The normal launch below retries with a fresh run.
    failing_bin = base / "copy-failure"
    executable(failing_bin / "cp", "#!/bin/sh\nexit 1\n")
    failed_env = env | {"AGENT_ENGINE": "opencode", "PATH": str(failing_bin) + os.pathsep + env["PATH"]}
    failed = launch(failed_env, "start", "plan", project, "check mount flags")
    assert failed.startswith("NOT_STARTED ") and "无法复制 OpenCode 离线缓存" in failed, failed
    records = home / ".local/share/reduction-agents"
    assert not any(records.rglob("pid")) and not any(records.rglob("mount-proof"))
    assert (cache / "offline-dependency").read_text() == "cached"
    print("PASS cache copy failure reported NOT_STARTED before any staff ran")

    for runtime in ("opencode", "claude"):
        settings = env | {"AGENT_ENGINE": runtime}
        started = launch(settings, "start", "plan", project, "check mount flags")
        assert started.startswith("RUN "), started
        run = started.split()[1]
        deadline = time.monotonic() + 10
        while True:
            status = launch(settings, "status", project, run)
            if not status.startswith("STATE running"):
                break
            assert time.monotonic() < deadline, status
            time.sleep(0.08)
        assert status.startswith("STATE done 0"), status
        proof = next((home / ".local/share/reduction-agents").glob(f"**/{run}/result/mount-proof"))
        flags = proof.read_text().strip().split(",")
        assert "ro" in flags and "rw" not in flags, (runtime, flags)
        print(f"PASS {runtime} plan received a read-only project mount")

    assert not (cache / "run-marker").exists()
    markers = home.glob(".local/share/reduction-agents/**/opencode-cache/run-marker")
    assert any(marker.read_text() == "probe" for marker in markers)
    subprocess.run(["git", "init", "-q", str(project)], check=True)
    tracked = project / "example.txt"
    tracked.write_text("before\n")
    subprocess.run(["git", "-C", str(project), "add", "example.txt"], check=True)
    tracked.write_text("after\n")
    assert "example.txt" in launch(env, "changes", project)
    print("PASS private offline cache and isolated change report")
