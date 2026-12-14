"""Check that the packaged components are enough to start a ticket.

The Windows workspace command resolves Git from its own runtime and runs commands
through its own shell.  This check points that resolver at an unpacked package and
runs a ticket-style shell command in the clean-machine environment, so a package
that silently relies on the developer's Git, Python, Node or WSL fails with the
missing component named.
"""
import json
from pathlib import Path
import subprocess
import sys

_ENV = Path(__file__).resolve().parents[1] / "env"
if str(_ENV) not in sys.path:
    sys.path.insert(0, str(_ENV))

import clean_machine  # noqa: E402

# Files the workspace launcher opens before it can run one command in a ticket.
REQUIRED = ("busybox.exe", "ReductionWorkspace.exe", "git/manifest.json")


def _bundled_git(runtime):
    """Resolve the Git executable declared by ``runtime/manifest.json``."""
    runtime = Path(runtime)
    try:
        data = json.loads((runtime / "manifest.json").read_text(encoding="utf-8"))
    except FileNotFoundError as error:
        raise FileNotFoundError(
            "The packaged Git manifest is missing; this package is incomplete") from error
    except json.JSONDecodeError as error:
        raise ValueError("The packaged Git manifest is not valid JSON") from error
    entry = data.get("entry") if isinstance(data, dict) else None
    if not isinstance(entry, str) or not entry:
        raise ValueError("The packaged Git manifest lacks an executable entry")
    if entry.startswith(("/", "\\")) or ":" in entry or "\\" in entry:
        raise ValueError(f"The packaged Git entry escapes its runtime: {entry}")
    parts = entry.split("/")
    if any(part in ("", ".", "..") for part in parts):
        raise ValueError(f"The packaged Git entry escapes its runtime: {entry}")
    root = runtime.resolve(strict=True)
    candidate = root.joinpath(*parts).resolve()
    if not candidate.is_relative_to(root):
        raise ValueError(f"The packaged Git entry escapes its runtime: {entry}")
    if not candidate.is_file():
        raise FileNotFoundError(f"The packaged Git executable is missing: {entry}")
    return candidate


def _package_problems(package):
    package = Path(package)
    problems = [name for name in REQUIRED if not (package / name).is_file()]
    if (package / "git/manifest.json").is_file():
        try:
            _bundled_git(package / "git")
        except (OSError, ValueError) as error:
            problems.append("git runtime: " + str(error))
    return problems


def check(package, env=None):
    """Raise ``CleanMachineError`` naming every component the package is missing."""
    if env is None:
        raise ValueError("Pass the clean-machine environment built by the fixture")
    clean_machine.assert_clean(env)
    problems = _package_problems(package)
    if problems:
        raise clean_machine.CleanMachineError(
            "The packaged components cannot start a ticket; missing: " + ", ".join(problems))
    return {"git": str(_bundled_git(Path(package) / "git")),
            "shell": str(Path(package) / "busybox.exe")}


def start_ticket(package, workspace, env=None, marker_name="ticket-started.txt"):
    """Run a ticket-style shell command with only the clean-machine ``PATH``."""
    if env is None:
        raise ValueError("Pass the clean-machine environment built by the fixture")
    clean_machine.assert_clean(env)
    check(package, env)
    workspace = Path(workspace)
    workspace.mkdir(parents=True, exist_ok=True)
    marker = workspace / marker_name
    env = {**env, "REDUCTION_TICKET_MARKER": str(marker)}
    subprocess.run(["sh", "-c", 'printf "started" > "$REDUCTION_TICKET_MARKER"'],
                   cwd=workspace, env=env, check=True)
    return marker.read_text(encoding="utf-8")
