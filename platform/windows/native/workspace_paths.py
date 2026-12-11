"""Pure mount, reachability and Git-runtime rules shared by the Windows launcher and its Linux tests."""
import shutil
from pathlib import Path

# A command that cannot find Git reports this exit code and plain message to the host.
GIT_MISSING_EXIT = 127
GIT_MISSING_MESSAGE = "Git 未安装\n"


def mounted(path, root):
    return path == root or path.is_relative_to(root)


def reachable_through_mounts(path, roots, holes):
    """True when a sandboxed command can reach ``path`` through at least one mount.

    Each mount exposes everything below it except the other mounts and the paths in
    ``holes``; a mount is never excluded from itself. ``path`` is therefore reachable
    when some mount contains it without one of those exclusions under the same mount
    covering it. This is the rule that keeps a launcher's private staging directory out
    of every command view.
    """
    mounts = list(roots)
    excluded = set(mounts) | set(holes)
    for root in mounts:
        if not mounted(path, root):
            continue
        if not any(mounted(path, hole) and hole != root and mounted(hole, root) for hole in excluded):
            return True
    return False


def git_runtime_layout(executable):
    """Return the Git executable next to its native DLLs, or ``None``.

    A bare ``git.exe`` is not enough: the launcher copies its sibling DLLs into the
    AppContainer, so a runtime without them would fail after the copy. Git for Windows
    keeps both in ``mingw64/bin`` or ``ucrt64/bin``; a portable layout keeps them next
    to ``git.exe``.
    """
    executable = Path(executable)
    root = executable.parent.parent
    for folder in (root / "mingw64" / "bin", root / "ucrt64" / "bin", executable.parent):
        binary = folder / executable.name
        if binary.is_file() and any(folder.glob("*.dll")):
            return binary
    return None


def find_git_runtime(path, which=shutil.which):
    """Resolve the first ``git.exe`` on ``path`` that ships its native DLLs."""
    for entry in path:
        folder = Path(entry.strip('"'))
        if not folder.is_absolute() or ".." in folder.parts:
            continue
        candidate = which(str(folder / "git"))
        if not candidate or Path(candidate).suffix.lower() != ".exe":
            continue
        runtime = git_runtime_layout(candidate)
        if runtime is not None:
            return runtime
    return None
