"""Pure mount/reachability rules shared by the Windows launcher and its Linux tests."""
import json
from pathlib import Path


def bundled_git_executable(runtime):
    """Resolve the Git executable declared by ``runtime/manifest.json``.

    Packaging owns the MinGit layout, so the manifest names the executable relative
    to the runtime and the launcher never repeats a fixed archive path. A runtime
    without a usable manifest is an incomplete package, not a machine without Git.
    """
    runtime = Path(runtime)
    manifest = runtime / "manifest.json"
    try:
        raw = manifest.read_text(encoding="utf-8")
    except FileNotFoundError as error:
        raise FileNotFoundError(
            "The packaged Git manifest is missing; this package is incomplete") from error
    try:
        data = json.loads(raw)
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
