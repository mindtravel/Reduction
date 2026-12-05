"""Prune old private release state without touching anything a release still names."""
import argparse
import fcntl
import json
import os
from pathlib import Path
import re
import shutil
import stat
import sys
import time

from release_state import sync_directory

DIGEST = re.compile(r"[a-f0-9]{64}")
NEWEST_CANDIDATES = 3
YOUNG_SECONDS = 24 * 60 * 60
FAILURE_SECONDS = 14 * 24 * 60 * 60
LOG_PATTERN = "internal-validation-*.log"
CHANNELS = ("beta", "stable")
LOCK_PATHS = (
    Path("internal/.build.lock"),
    Path("internal.lock"),
    Path("version-code.lock"),
    *(Path(channel + ".lock") for channel in CHANNELS),
    *(Path(channel + ".prepare.lock") for channel in CHANNELS),
)
RETIRED_PREFIX = ".retired-prune-"


class RetentionError(ValueError):
    """A prune request that would touch an unsafe or live path."""


def _relative(path, root):
    return path.relative_to(root).as_posix()


def _lstat(path):
    try:
        return path.lstat()
    except FileNotFoundError:
        return None


def _check(path, root):
    """Return the lstat of an existing path, refusing symlinks and escapes."""
    info = _lstat(path)
    if info is None:
        return None
    if stat.S_ISLNK(info.st_mode):
        raise RetentionError(f"refusing symlink: {_relative(path, root)}")
    resolved = path.resolve()
    if not resolved.is_relative_to(root):
        raise RetentionError(f"refusing path outside the state root: {_relative(path, root)}")
    if not (stat.S_ISDIR(info.st_mode) or stat.S_ISREG(info.st_mode)):
        raise RetentionError(f"refusing special path: {_relative(path, root)}")
    return info


def _read_json(path, root):
    info = _check(path, root)
    if info is None:
        return None
    if not stat.S_ISREG(info.st_mode):
        raise RetentionError(f"refusing non-file receipt: {_relative(path, root)}")
    try:
        return json.loads(path.read_bytes())
    except (OSError, ValueError) as error:
        raise RetentionError(f"cannot read {_relative(path, root)}: {error}") from error


def _candidate_name(value):
    return value if isinstance(value, str) and DIGEST.fullmatch(value) else None


def sealed_candidates(root):
    """Candidates named by any channel's seal, including archived superseded seals."""
    found = set()
    for seal_path in root.glob("*/*/seal.json"):
        seal = _read_json(seal_path, root)
        candidate = _candidate_name(seal.get("candidate")) if isinstance(seal, dict) else None
        if candidate:
            found.add(candidate)
    return found


def latest_candidate(root):
    record = _read_json(root / "internal/latest.json", root)
    if record is None:
        return None
    if not isinstance(record, dict):
        raise RetentionError("invalid internal/latest.json")
    candidate = _candidate_name(record.get("candidate"))
    if record.get("candidate") is not None and candidate is None:
        raise RetentionError("invalid candidate in internal/latest.json")
    return candidate


def quick_latest_candidate(root):
    record = _read_json(root / "internal" / "quick" / "latest.json", root)
    if record is None:
        return None
    if not isinstance(record, dict):
        raise RetentionError("invalid internal/quick/latest.json")
    candidate = _candidate_name(record.get("candidate"))
    if record.get("candidate") is not None and candidate is None:
        raise RetentionError("invalid candidate in internal/quick/latest.json")
    return candidate


def live_resume_candidates(root):
    """Candidates whose frozen checkpoint may still resume into a build."""
    found = set()
    internal = root / "internal"
    if _check(internal, root) is None:
        return found
    for frozen in sorted(internal.glob(".frozen-*")):
        info = _check(frozen, root)
        if info is None or not stat.S_ISDIR(info.st_mode):
            continue
        stage = _read_json(frozen / "stage.json", root)
        candidate = _candidate_name(stage.get("candidate")) if isinstance(stage, dict) else None
        if candidate:
            found.add(candidate)
    return found


def _path_size(path, root):
    info = _check(path, root)
    if info is None:
        return 0
    if stat.S_ISREG(info.st_mode):
        return info.st_size
    total = 0
    for base, directories, names in os.walk(path, followlinks=False):
        for name in names:
            child = Path(base) / name
            child_info = child.lstat()
            if not stat.S_ISLNK(child_info.st_mode):
                total += child_info.st_size
    return total


class Removal:
    def __init__(self, path, kind, size):
        self.path = path
        self.kind = kind
        self.size = size


class Plan:
    def __init__(self, root, removals, candidates):
        self.root = root
        self.removals = removals
        self.candidates = candidates

    @property
    def total_bytes(self):
        return sum(removal.size for removal in self.removals)


def _candidate_mtime(entry):
    receipt = entry / "candidate.json"
    info = _lstat(receipt)
    if info is not None:
        return info.st_mtime
    return entry.lstat().st_mtime


def _candidate_age_mtime(entry):
    return max(_candidate_mtime(entry), entry.lstat().st_mtime)


def _add_removal(removals, seen, path, kind, root):
    if path in seen:
        return
    info = _check(path, root)
    if info is None:
        return
    seen.add(path)
    removals.append(Removal(path, kind, _path_size(path, root)))


def build_plan(root, now=None):
    if now is None:
        now = time.time()
    root = Path(root)
    internal = root / "internal"
    protected = sealed_candidates(root)
    latest = latest_candidate(root)
    if latest:
        protected.add(latest)
    live_resume = live_resume_candidates(root)

    candidates = []
    if _check(internal, root) is not None:
        for entry in sorted(internal.iterdir()):
            if not DIGEST.fullmatch(entry.name):
                continue
            info = _check(entry, root)
            if info is None or not stat.S_ISDIR(info.st_mode):
                continue
            candidates.append(entry)
    with_receipt = [entry for entry in candidates if _lstat(entry / "candidate.json") is not None]
    newest = {entry.name for entry in sorted(with_receipt, key=_candidate_mtime, reverse=True)[:NEWEST_CANDIDATES]}

    removals = []
    seen = set()
    for entry in candidates:
        if entry.name in protected or entry.name in newest:
            continue
        if now - _candidate_age_mtime(entry) < YOUNG_SECONDS:
            continue
        _add_removal(removals, seen, entry, "candidate", root)
        for name in ("build-runs", "frontend-evidence"):
            _add_removal(removals, seen, internal / name / entry.name, name, root)

    quick = internal / "quick"
    quick_latest = quick_latest_candidate(root)
    if quick_latest:
        protected.add(quick_latest)
    quick_candidates = []
    if _check(quick, root) is not None:
        for entry in sorted(quick.iterdir()):
            if not DIGEST.fullmatch(entry.name):
                continue
            info = _check(entry, root)
            if info is None or not stat.S_ISDIR(info.st_mode):
                continue
            quick_candidates.append(entry)
        quick_with_receipt = [entry for entry in quick_candidates
                              if _lstat(entry / "candidate.json") is not None]
        quick_newest = {entry.name for entry in sorted(quick_with_receipt, key=_candidate_mtime,
                                                       reverse=True)[:NEWEST_CANDIDATES]}
        for entry in quick_candidates:
            if entry.name in protected or entry.name in quick_newest:
                continue
            if now - _candidate_age_mtime(entry) < YOUNG_SECONDS:
                continue
            _add_removal(removals, seen, entry, "quick-candidate", root)
            for name in ("build-runs", "frontend-evidence"):
                _add_removal(removals, seen, quick / name / entry.name, "quick-" + name, root)

    if _check(internal, root) is not None:
        for entry in sorted(internal.glob(".resume-*")):
            info = _check(entry, root)
            if info is None:
                continue
            kept = entry.name[len(".resume-"):]
            if any(candidate.startswith(kept) for candidate in live_resume):
                continue
            if now - info.st_mtime < YOUNG_SECONDS:
                continue
            _add_removal(removals, seen, entry, "resume", root)

    for failures in sorted(root.glob("*/failures")):
        info = _check(failures, root)
        if info is None or not stat.S_ISDIR(info.st_mode):
            continue
        for entry in sorted(failures.iterdir()):
            entry_info = _check(entry, root)
            if entry_info is None:
                continue
            if now - entry_info.st_mtime < FAILURE_SECONDS:
                continue
            _add_removal(removals, seen, entry, "failure", root)

    for log in sorted(root.glob(LOG_PATTERN)):
        info = _check(log, root)
        if info is None or not stat.S_ISREG(info.st_mode):
            continue
        if now - info.st_mtime < FAILURE_SECONDS:
            continue
        _add_removal(removals, seen, log, "log", root)

    removals.sort(key=lambda removal: str(removal.path))
    return Plan(root, removals, candidates)


def _retired_path(path):
    return path.parent / (RETIRED_PREFIX + path.name)


def _remove_unchecked(path):
    info = path.lstat()
    if stat.S_ISDIR(info.st_mode):
        shutil.rmtree(path)
    else:
        path.unlink()


def _retire_and_remove(path, root):
    if _check(path, root) is None:
        return
    retired = _retired_path(path)
    if _lstat(retired) is not None:
        _check(retired, root)
        _remove_unchecked(retired)
    path.rename(retired)
    sync_directory(path.parent)
    _remove_unchecked(retired)
    sync_directory(path.parent)


def _cleanup_retired(root):
    parents = [root, root / "internal", root / "internal/build-runs", root / "internal/frontend-evidence",
               root / "internal/quick", root / "internal/quick/build-runs",
               root / "internal/quick/frontend-evidence",
               *(root / channel / "failures" for channel in CHANNELS)]
    for parent in parents:
        info = _check(parent, root)
        if info is None or not stat.S_ISDIR(info.st_mode):
            continue
        for entry in sorted(parent.glob(RETIRED_PREFIX + "*")):
            _check(entry, root)
            _remove_unchecked(entry)
        sync_directory(parent)


def held_locks(root):
    held = []
    for relative in LOCK_PATHS:
        path = root / relative
        try:
            fd = os.open(path, os.O_RDWR | os.O_NOFOLLOW)
        except FileNotFoundError:
            continue
        except OSError as error:
            raise RetentionError(f"cannot inspect lock {relative.as_posix()}: {error}") from error
        try:
            try:
                fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                held.append(relative.as_posix())
            else:
                fcntl.flock(fd, fcntl.LOCK_UN)
        finally:
            os.close(fd)
    return held


def _state_root(state):
    root = Path(state)
    if root.is_symlink():
        raise RetentionError(f"state directory is a symlink: {root}")
    if not root.exists():
        raise RetentionError(f"state directory does not exist: {root}")
    root = root.resolve()
    if not root.is_dir():
        raise RetentionError(f"state path is not a directory: {root}")
    return root


def _summary(applied, removals):
    total = sum(removal.size for removal in removals)
    if applied:
        return f"prune: removed {len(removals)} paths ({total} bytes)"
    return f"prune: dry run: would remove {len(removals)} paths ({total} bytes)"


def run(state, apply=False, now=None):
    root = _state_root(state)
    held = held_locks(root)
    if held:
        raise RetentionError("release is running; locked: " + ", ".join(held))
    plan = build_plan(root, now=now)
    if apply:
        _cleanup_retired(root)
        for removal in plan.removals:
            _retire_and_remove(removal.path, root)
    return {
        "applied": bool(apply),
        "root": root,
        "removals": plan.removals,
        "bytes": plan.total_bytes,
        "candidates": plan.candidates,
        "summary": _summary(apply, plan.removals),
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply", action="store_true", help="remove the planned paths instead of only reporting them")
    parser.add_argument("state", help="private release state directory")
    args = parser.parse_args(argv)
    try:
        result = run(args.state, apply=args.apply)
    except RetentionError as error:
        sys.exit(f"prune: {error}")
    for removal in result["removals"]:
        action = "remove" if args.apply else "would remove"
        print(f"{action} {_relative(removal.path, result['root'])} "
              f"({removal.size} bytes, {removal.kind})")
    print(result["summary"])


if __name__ == "__main__":
    main()
