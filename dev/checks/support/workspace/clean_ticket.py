"""Check that the packaged components are enough to start a ticket.

The Windows workspace command resolves Git from its own runtime and runs commands
through its own shell.  This check points that resolver at an unpacked package and
runs a ticket-style shell command in the clean-machine environment, so a package
that silently relies on the developer's Git, Python, Node or WSL fails with the
missing component named.
"""
from pathlib import Path
import subprocess
import sys

import clean_machine

_HERE = Path(__file__).resolve()
_NATIVE = _HERE.parents[4] / "platform/windows/native"
_ENV = _HERE.parents[1] / "env"
for _path in (_NATIVE, _ENV):
    if str(_path) not in sys.path:
        sys.path.insert(0, str(_path))

import clean_machine  # noqa: E402
from workspace_paths import bundled_git_executable  # noqa: E402

# Files the workspace launcher opens before it can run one command in a ticket.
REQUIRED = ("busybox.exe", "ReductionWorkspace.exe", "git/manifest.json")


def _package_problems(package):
    package = Path(package)
    problems = [name for name in REQUIRED if not (package / name).is_file()]
    if (package / "git/manifest.json").is_file():
        try:
            bundled_git_executable(package / "git")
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
    return {"git": str(bundled_git_executable(Path(package) / "git")),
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
