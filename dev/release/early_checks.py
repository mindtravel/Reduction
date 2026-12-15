"""Run the checks a task branch can run before packaging or installing."""
import argparse
import fnmatch
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "dev/release"))
from requirements import load_requirements, windows_environment  # noqa: E402
import windows_checks  # noqa: E402

SKIP_DIRS = {".git", "build", "node_modules", ".gradle", ".kotlin", ".idea", "dist"}


def git(*args):
    return subprocess.check_output(["git", "-C", str(ROOT), *args], text=True).strip()


def default_base():
    for candidate in ("beta", "main", "origin/beta", "origin/main"):
        try:
            return git("merge-base", "HEAD", candidate)
        except subprocess.CalledProcessError:
            continue
    return "HEAD"


def resolve_base(ref):
    try:
        return git("merge-base", "HEAD", ref)
    except subprocess.CalledProcessError:
        return ref


def changed_files(base):
    tracked = git("diff", "--name-only", "--diff-filter=ACMRT", base).splitlines()
    untracked = git("ls-files", "--others", "--exclude-standard").splitlines()
    return sorted({name for name in tracked + untracked if name})


def module_directories():
    modules = []
    for base, directories, files in os.walk(ROOT):
        directories[:] = [name for name in directories if name not in SKIP_DIRS]
        if "build.gradle.kts" in files or "build.gradle" in files:
            relative = Path(base).relative_to(ROOT).as_posix()
            if relative == ".":
                continue
            modules.append((relative, ":" + relative.replace("/", ":")))
    return sorted(modules, key=lambda row: len(row[0]), reverse=True)


def deepest_module(path, modules):
    for directory, project in modules:
        if path == directory or path.startswith(directory + "/"):
            return project
    return None


def projects_for(changed, modules):
    projects = set()
    for path in changed:
        project = deepest_module(path, modules)
        if project is None:
            for prefix in ("dev/checks/", "docs/"):
                if path.startswith(prefix):
                    project = deepest_module(path[len(prefix):], modules)
                    if project is not None:
                        break
        if project is not None:
            projects.add(project)
    return projects


def web_asset_sources():
    path = ROOT / "dev/build/web-layout.json"
    if not path.is_file():
        return set()
    data = json.loads(path.read_text(encoding="utf-8"))
    return {row["source"] for row in data.get("assets", []) if isinstance(row, dict) and row.get("source")}


def frontend_changed(changed):
    sources = web_asset_sources()
    return any(path in sources or path.startswith(("plugin/skin/", "app/desktop-host/resources/"))
               or path in {"dev/build/assemble-web-assets.mjs", "dev/build/web-layout.json",
                           "dev/build/build-skins.mjs"}
               for path in changed)


def stage_gradle_task(stage_id):
    data = json.loads((ROOT / "dev/release/stages.json").read_text(encoding="utf-8"))
    row = next((row for row in data["stages"] if row["id"] == stage_id), None)
    task = row.get("gradleTask") if row else None
    return (task if task.startswith(":") else ":" + task) if isinstance(task, str) else None


def matches(patterns, paths):
    return any(fnmatch.fnmatchcase(path, pattern) for pattern in patterns for path in paths)


def slot_build_command(command):
    return ["bash", str(ROOT / "dev/build/build-lock.sh"), "with_build_slot", *command]


def module_gate_tasks(projects, env):
    if not projects:
        return []
    inventory = ROOT / "build/reports/gate-tasks.json"
    run_step("gate task list", slot_build_command(
        [*gradle_base_command(), "--console=plain", "-q", ":writeGateTaskList"]), env=env)
    data = json.loads(inventory.read_text(encoding="utf-8"))
    result = subprocess.run(slot_build_command(
                                [*gradle_base_command(), "--console=plain", ":verifyRelease", "--dry-run"]),
                            cwd=ROOT, env=env, text=True, capture_output=True, errors="replace")
    if result.returncode != 0:
        print(result.stdout, end="")
        print(result.stderr, end="", file=sys.stderr)
        raise SystemExit(result.returncode)
    in_gate = set(re.findall(r"(?m)^(:[^\s]+)\s+SKIPPED\s*$", result.stdout))
    tasks = []
    for project in sorted(projects):
        for name in data.get("projects", {}).get(project, []):
            path = f"{project}:{name}"
            if path in in_gate:
                tasks.append(path)
    return tasks


def early_windows_checks(changed):
    selected = []
    for check in windows_checks.CHECKS:
        if not check.early:
            continue
        patterns = (*check.scripts, *check.products)
        if matches(patterns, changed):
            selected.append(check.id)
    return selected


def gradle_base_command():
    raw = os.environ.get("GRADLE", "").strip()
    command = shlex.split(raw) if raw else [str(ROOT / "gradlew")]
    return [str(ROOT / "gradlew") if Path(part).name == "gradlew" else part for part in command]


def run_step(name, command, *, cwd=ROOT, env=None, display=None):
    started = time.monotonic()
    print(f"early-checks: {display or name}", flush=True)
    result = subprocess.run(command, cwd=cwd, env=env, text=True, capture_output=True,
                            errors="replace")
    elapsed = time.monotonic() - started
    if result.stdout:
        print(result.stdout, end="" if result.stdout.endswith("\n") else "\n", flush=True)
    if result.stderr:
        print(result.stderr, end="" if result.stderr.endswith("\n") else "\n", file=sys.stderr, flush=True)
    print(f"early-checks: {name} {'passed' if result.returncode == 0 else 'failed'} in {elapsed:.3f}s", flush=True)
    if result.returncode != 0:
        raise SystemExit(result.returncode)


def to_windows_path(path):
    text = str(path)
    if re.match(r"^[A-Za-z]:[\\/]", text) or text.startswith("\\\\"):
        return text
    return subprocess.check_output(["wslpath", "-w", text], text=True).strip()


def run_early_windows(selected, env):
    requirements = load_requirements(ROOT)
    powershell = os.environ.get("REDUCTION_WINDOWS_POWERSHELL") or requirements["REDUCTION_POWERSHELL"]
    java_home = os.environ.get("REDUCTION_WINDOWS_JAVA_HOME") or requirements["REDUCTION_WINDOWS_JAVA_HOME"]
    if not powershell or not Path(powershell).is_file():
        raise SystemExit("early-checks: Windows PowerShell is required for " + ", ".join(selected))
    if not java_home:
        raise SystemExit("early-checks: REDUCTION_WINDOWS_JAVA_HOME is required for " + ", ".join(selected))
    distribution = ROOT / "platform/windows/build/install/reduction"
    needs_distribution = any(check in selected for check in ("CARD01", "WORKSPACEHOST01", "REPLY01"))
    if needs_distribution or not (distribution / "lib/desktop.jar").is_file():
        run_step("installDist", slot_build_command(
            [*gradle_base_command(), "--console=plain", ":platform:windows:installDist"]), env=env)
    command = [
        str(powershell), "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
        "-File", to_windows_path(ROOT / "dev/checks/platform/windows/early-checks.ps1"),
        "-Root", to_windows_path(ROOT),
        "-Checks", ",".join(selected),
        "-Distribution", to_windows_path(distribution),
        "-JavaHome", to_windows_path(java_home),
    ]
    optional = (
        ("CardPython", "REDUCTION_WINDOWS_CARD_PYTHON"),
        ("CardNode", "REDUCTION_WINDOWS_CARD_NODE"),
        ("WebView2Package", "REDUCTION_WINDOWS_WEBVIEW2_PACKAGE"),
        ("WorkspaceCache", "REDUCTION_WINDOWS_SHELL_CACHE"),
    )
    child_env = dict(env)
    forward = {}
    for flag, variable in optional:
        value = os.environ.get(variable, "").strip()
        if value:
            command.extend(["-" + flag, to_windows_path(value) if value.startswith("/") else value])
            if variable == "REDUCTION_WINDOWS_SHELL_CACHE":
                forward[variable] = to_windows_path(value)
    child_env.update(windows_environment(child_env, PSModulePath="", **forward))
    run_step("windows checks (" + ", ".join(selected) + ")", command, env=child_env)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", help="compare the working tree against this commit or branch")
    args = parser.parse_args(argv)
    base = resolve_base(args.base) if args.base else default_base()
    changed = changed_files(base)
    if not changed:
        print(f"early-checks: no changes against {base}")
        return 0
    print("early-checks: changed " + base + " -> " + " ".join(changed), flush=True)
    started = time.monotonic()
    modules = module_directories()
    projects = projects_for(changed, modules)
    env = dict(os.environ)
    tasks = set(module_gate_tasks(projects, env))
    if frontend_changed(changed):
        for stage in ("quick-ui", "frontend"):
            task = stage_gradle_task(stage)
            if task:
                tasks.add(task)
    docs_changed = [path for path in changed if path.startswith("docs/") or path.endswith(".md")]
    if docs_changed:
        for stage in ("quick-ui",):
            if any(path.startswith("docs/plugin/standard/") for path in docs_changed):
                task = stage_gradle_task(stage)
                if task:
                    tasks.add(task)
        if any(path.startswith("docs/plugin/harness/") for path in docs_changed):
            tasks.add(":verifyHarnessReceipts")
    if tasks:
        run_step("module gates", slot_build_command(
            [*gradle_base_command(), "--console=plain", "--continue", *sorted(tasks)]), env=env)
    if docs_changed:
        run_step("layout and docs", ["npm", "run", "test:layout", "--prefix", "dev/checks"], env=env)
        run_step("release workflow document", ["node", "--test",
                 "dev/checks/dev/release/windows-retention.test.mjs"], env=env)
    selected = early_windows_checks(changed)
    if selected:
        run_early_windows(selected, env)
    print(f"early-checks: passed in {time.monotonic() - started:.3f}s", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
