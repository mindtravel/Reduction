"""Pure mount/reachability rules shared by the Windows launcher and its Linux tests."""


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
