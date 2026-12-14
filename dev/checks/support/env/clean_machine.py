"""A minimal environment that resembles a fresh user machine.

The development host has Git, WSL, `gh`, Python, Node and `REDUCTION_*` overrides on
`PATH` and in the environment.  A product that silently depends on one of them passes
here and fails on a real machine.  This fixture strips the environment to a temporary
`PATH` that contains only a shell and points the application at its packaged tools.
"""
import os
from pathlib import Path
import shutil

FORBIDDEN_TOOLS = ("git", "gh", "python", "python3", "node", "npm", "wsl")
DEV_ONLY_VARIABLES = (
    "REDUCTION_GIT", "REDUCTION_PYTHON", "REDUCTION_NODE", "REDUCTION_WSL",
    "REDUCTION_MODEL_CACHE", "REDUCTION_WINDOWS_JAVA", "REDUCTION_WINDOWS_JAVA_HOME",
    "REDUCTION_TEST_JAVA", "REDUCTION_WINDOWS_WORK_DIR", "GH_TOKEN", "GITHUB_TOKEN",
)


class CleanMachineError(RuntimeError):
    """The check needed a tool that a fresh user machine does not have."""


def system_shell():
    return shutil.which("sh") or "/bin/sh"


def sanitized_bin(base):
    """Create a ``PATH`` directory with only a system shell in it."""
    folder = Path(base) / "clean-bin"
    folder.mkdir(parents=True, exist_ok=True)
    shell = folder / "sh"
    if not shell.exists():
        shell.symlink_to(system_shell())
    return folder


def environment(base, extra=None):
    """Return an environment with no development tools or overrides on ``PATH``."""
    base = Path(base)
    env = {key: value for key, value in os.environ.items()
           if key not in DEV_ONLY_VARIABLES and not key.startswith("REDUCTION_")
           and key not in ("PYTHONPATH", "PYTHONHOME")}
    env["PATH"] = str(sanitized_bin(base))
    env["HOME"] = str(base / "home")
    Path(env["HOME"]).mkdir(parents=True, exist_ok=True)
    env["TMPDIR"] = env["TEMP"] = env["TMP"] = str(base / "tmp")
    Path(env["TMPDIR"]).mkdir(parents=True, exist_ok=True)
    if extra:
        env.update(extra)
    return env


def present_tools(env=None):
    env = env or environment(Path(os.environ.get("TMPDIR", "/tmp")))
    found = []
    for name in FORBIDDEN_TOOLS:
        if shutil.which(name, path=env["PATH"]):
            found.append(name)
    return found


def assert_clean(env=None):
    found = present_tools(env)
    if found:
        raise CleanMachineError("The clean-machine PATH still exposes: " + ", ".join(found))
