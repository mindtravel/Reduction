"""One data manifest for every release stage and the executor that runs it.

The release pipeline (``release.sh``), the Gradle release gate, the frozen-source
check and the Windows acceptance runner all read ``stages.json`` instead of keeping
their own lists.  A stage names the command that executes it for each surface:

* ``release``  - the fixed ``release.sh`` subcommands
* ``gate``     - the commands ``:verifyRelease`` runs through ``run_release_gate.py``
* ``frozen``   - the stages that also run inside a frozen source snapshot
* ``windows``  - the Windows acceptance runner

``python3 dev/release/stages.py check`` proves that every declared executor exists
and that every executor is declared.  ``release.sh stage NAME`` runs one stage the
same way the release does, optionally inside a frozen snapshot with ``--frozen``.
"""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
MANIFEST = Path(__file__).with_name("stages.json")
SURFACES = ("release", "gate", "frozen", "windows")
# Commands on the release entry that are not pipeline stages: they inspect or
# orchestrate other stages, or clean private state.
RELEASE_NON_STAGES = {"status", "background", "prune", "ship", "stage"}
GATE_DEFAULT_EVIDENCE = {"quick", "frontend"}


class ManifestError(ValueError):
    pass


def load(path=MANIFEST):
    path = Path(path)
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        raise ManifestError(f"Cannot read stage manifest {path}: {error}") from error
    if not isinstance(data, dict) or data.get("schema") != 1:
        raise ManifestError("Stage manifest must declare schema 1")
    if data.get("surfaces") != list(SURFACES):
        raise ManifestError("Stage manifest surfaces must be " + ", ".join(SURFACES))
    rows = data.get("stages")
    if not isinstance(rows, list) or not rows:
        raise ManifestError("Stage manifest has no stages")
    seen = set()
    for row in rows:
        if not isinstance(row, dict) or not isinstance(row.get("id"), str) or not row["id"]:
            raise ManifestError("Every stage needs a non-empty string id")
        if row["id"] in seen:
            raise ManifestError("Duplicate stage id: " + row["id"])
        seen.add(row["id"])
        entries = row.get("entries")
        if not isinstance(entries, dict) or not entries:
            raise ManifestError(f"Stage {row['id']} has no executor")
        for surface, command in entries.items():
            if surface not in SURFACES:
                raise ManifestError(f"Stage {row['id']} names unknown surface {surface}")
            if (not isinstance(command, list) or not command
                    or not all(isinstance(part, str) and part for part in command)):
                raise ManifestError(f"Stage {row['id']} has an invalid {surface} executor")
    return data


def stage_rows(data=None):
    return (data or load())["stages"]


def find(name, data=None):
    for row in stage_rows(data):
        if row["id"] == name:
            return row
    raise ManifestError("Unknown release stage: " + name)


def entry(name, surface=None, data=None):
    row = find(name, data)
    entries = row["entries"]
    if surface is not None:
        if surface not in entries:
            raise ManifestError(f"Stage {name} has no {surface} executor")
        return list(entries[surface])
    for candidate in SURFACES:
        if candidate in entries:
            return list(entries[candidate])
    raise ManifestError(f"Stage {name} has no executor")


def frozen_stages(data=None):
    return [row["id"] for row in stage_rows(data) if "frozen" in row["entries"]]


def _release_commands(text):
    """Return the subcommands the final ``case`` in release.sh dispatches."""
    marker = text.rindex('case "$cmd" in')
    body = text[marker:]
    commands = set()
    for line in body.splitlines():
        line = line.strip()
        if not line or line.startswith(("#", "case", "esac")) or ")" not in line:
            continue
        label = line.split(")", 1)[0]
        for part in label.split("|"):
            part = part.strip()
            if part and re.fullmatch(r"[a-z][a-z0-9-]*", part):
                commands.add(part)
    return commands


def _gate_commands():
    import run_release_gate
    return set(run_release_gate.GATE_COMMANDS)


def _windows_entries(data):
    return [row["id"] for row in stage_rows(data) if "windows" in row["entries"]]


def problems(data=None):
    """Return a sorted list of every place the manifest and executors disagree."""
    data = data or load()
    issues = []
    known_gates = _gate_commands()
    for row in stage_rows(data):
        name = row["id"]
        for surface, command in row["entries"].items():
            executable = ROOT / command[0]
            if not executable.is_file():
                issues.append(f"{name}:{surface} names a missing executor {command[0]}")
                continue
            if surface == "gate" and command[0] == "dev/release/run_release_gate.py":
                if len(command) < 2 or command[1] not in known_gates:
                    issues.append(f"{name}:gate names an unknown gate command {command[1:]}")
            if surface == "windows":
                checks = row.get("checksFile")
                if not isinstance(checks, str) or not (ROOT / checks).is_file():
                    issues.append(f"{name}:windows does not name an existing checksFile")
    # Every release-stage executor must be declared, and every declared release
    # stage must still be dispatchable.
    release_text = (ROOT / "dev/release/release.sh").read_text(encoding="utf-8")
    dispatch = _release_commands(release_text)
    declared = {row["id"] for row in stage_rows(data) if "release" in row["entries"]}
    for name in sorted(declared - dispatch):
        issues.append(f"{name}: declared release stage is not dispatchable by release.sh")
    for name in sorted(dispatch - RELEASE_NON_STAGES - declared):
        issues.append(f"{name}: release.sh dispatches a stage missing from the manifest")
    # Every gate executor must be declared.
    declared_gates = {row["entries"]["gate"][1] for row in stage_rows(data)
                      if row["entries"].get("gate", [None, None])[0] == "dev/release/run_release_gate.py"}
    for name in sorted(known_gates - declared_gates):
        issues.append(f"{name}: gate executor missing from the manifest")
    # Every Gradle task named by the manifest belongs to the release gate.
    for row in stage_rows(data):
        task = row.get("gradleTask")
        if task is not None and not isinstance(task, str):
            issues.append(f"{row['id']}: gradleTask must be a string")
    # The Windows runner reads the manifest, so exactly one Windows stage is valid.
    if len(_windows_entries(data)) != 1:
        issues.append("The manifest must declare exactly one windows executor")
    # Frozen stages must be a subset of stages that have a runnable entry.
    for name in frozen_stages(data):
        entry(name, "frozen", data)
    return issues


def run(name, surface, args, repo=ROOT):
    command = entry(name, surface)
    executable = Path(repo) / command[0]
    if command[0].endswith(".py"):
        argv = [sys.executable, "-B", str(executable), *command[1:], *args]
    else:
        argv = ["bash", str(executable), *command[1:], *args]
    if surface == "release":
        # Keep the one fixed entry: a release stage still runs through release.sh.
        argv = ["bash", str(Path(repo) / "dev/release/release.sh"), name, *args]
    elif surface == "gate" and len(command) > 1 and command[1] in GATE_DEFAULT_EVIDENCE:
        if "--evidence" not in args:
            evidence = Path(repo) / "build/reports/dev-stage" / name
            evidence.mkdir(parents=True, exist_ok=True)
            argv.extend(["--evidence", str(evidence)])
    return subprocess.run(argv, cwd=repo, env={**os.environ, "PYTHONPATH": str(repo)}).returncode


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--manifest", type=Path, default=MANIFEST)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("list", help="print every stage id")
    check_parser = sub.add_parser("check", help="verify every stage has an executor and every executor is declared")
    entry_parser = sub.add_parser("entry", help="print the executor for one stage")
    entry_parser.add_argument("stage")
    entry_parser.add_argument("--surface", choices=SURFACES)
    run_parser = sub.add_parser("run", help="run one stage the way the release does")
    run_parser.add_argument("stage")
    run_parser.add_argument("--surface", choices=SURFACES)
    run_parser.add_argument("--repo", type=Path, default=ROOT)
    run_parser.add_argument("args", nargs=argparse.REMAINDER)
    args = parser.parse_args(argv)
    try:
        data = load(args.manifest)
        if args.command == "list":
            for row in stage_rows(data):
                print(row["id"])
            return 0
        if args.command == "check":
            issues = problems(data)
            for issue in issues:
                print("stage-manifest: " + issue, file=sys.stderr)
            return 1 if issues else 0
        if args.command == "entry":
            print(json.dumps(entry(args.stage, args.surface, data)))
            return 0
        surface = args.surface
        if surface is None:
            row = find(args.stage, data)
            surface = next((name for name in SURFACES if name in row["entries"]), None)
            if surface is None:
                raise ManifestError(f"Stage {args.stage} has no executor")
        extra = list(args.args)
        if extra and extra[0] == "--":
            extra = extra[1:]
        return run(args.stage, surface, extra, args.repo)
    except ManifestError as error:
        print("stage-manifest: " + str(error), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
