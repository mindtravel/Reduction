"""Materialize a command's approved directories in its private Windows staging tree."""
import contextlib
import ctypes
from ctypes import wintypes
import hashlib
import os
from pathlib import Path
import shutil
import stat
import tempfile

kernel = ctypes.WinDLL("kernel32", use_last_error=True)
kernel.CreateFileW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, wintypes.LPVOID,
                              wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE]
kernel.CreateFileW.restype = wintypes.HANDLE
kernel.CloseHandle.argtypes = [wintypes.HANDLE]
invalid = ctypes.c_void_p(-1).value


@contextlib.contextmanager
def held_directory(path):
    # Deny rename/delete while walking this component. Open a junction itself, never its target.
    handle = kernel.CreateFileW(str(path), 0x80, 3, None, 3, 0x02200000, None)
    if handle == invalid:
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        attributes = path.lstat().st_file_attributes
        if attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT or not attributes & stat.FILE_ATTRIBUTE_DIRECTORY:
            raise ValueError(f"Workspace directory is linked or has changed: {path}")
        yield
    finally:
        kernel.CloseHandle(handle)


@contextlib.contextmanager
def held_path(path):
    with contextlib.ExitStack() as stack:
        for parent in [*reversed(path.parents), path]:
            stack.enter_context(held_directory(parent))
        yield


@contextlib.contextmanager
def checked_file(path):
    import msvcrt
    handle = kernel.CreateFileW(str(path), 0x80000000, 1, None, 3, 0x00200000, None)
    if handle == invalid:
        raise ctypes.WinError(ctypes.get_last_error())
    with os.fdopen(msvcrt.open_osfhandle(handle, os.O_RDONLY | os.O_BINARY), "rb") as stream:
        info = os.fstat(stream.fileno())
        if (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or
                info.st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT):
            raise ValueError(f"Linked or special workspace file: {path}")
        yield stream



def file_digest(stream):
    return hashlib.file_digest(stream, "sha256").hexdigest()


def visit(root, skip, check, copy_to=None):
    entries = {}
    def walk(folder):
        with held_directory(folder):
            for path in folder.iterdir():
                check()
                if path in skip:
                    continue
                rel = path.relative_to(root)
                attributes = path.lstat().st_file_attributes
                if attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT:
                    raise ValueError(f"Linked workspace entry: {path}")
                target = copy_to / rel if copy_to is not None else None
                if attributes & stat.FILE_ATTRIBUTE_DIRECTORY:
                    entries[rel] = None
                    if target is not None:
                        target.mkdir()
                    walk(path)
                else:
                    with checked_file(path) as src:
                        if target is not None:
                            with target.open("xb") as dst:
                                shutil.copyfileobj(src, dst)
                            src.seek(0)
                        entries[rel] = file_digest(src)
    walk(root)
    return entries


class Mount:
    def __init__(self, host, stage, writable, excluded, check):
        self.host = host
        self.stage = stage
        self.writable = writable
        self.excluded = excluded
        self.check = check
        stage.mkdir()
        with held_path(host):
            self.before = visit(host, excluded, check, stage)

    def changes(self):
        # Excluded paths, including nested mounts, must not be created under this mount.
        reserved = [p.relative_to(self.host) for p in self.excluded if p.is_relative_to(self.host)]
        after = visit(self.stage, set(), self.check)
        if any(any(rel.is_relative_to(p) for p in reserved) for rel in after):
            raise ValueError("Command created an excluded workspace path")
        changed = {rel for rel in self.before.keys() | after.keys()
                   if self.before.get(rel, False) != after.get(rel, False)}
        if changed and not self.writable:
            raise PermissionError("Read-only workspace staging was modified")
        for rel in changed:
            if rel in self.before and rel in after and (self.before[rel] is None) != (after[rel] is None):
                raise ValueError("Replacing a directory with a file or vice versa requires separate commands")
        return after, changed

    def committed_state(self, path):
        try:
            info = path.lstat()
        except FileNotFoundError:
            return False
        if info.st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT:
            raise ValueError(f"Linked workspace entry: {path}")
        if stat.S_ISDIR(info.st_mode):
            return None
        with checked_file(path) as stream:
            return file_digest(stream)

    def preflight(self, changed):
        with held_path(self.host):
            for rel in changed:
                self.check()
                parent = rel.parent
                while parent != Path(".") and parent not in self.before:
                    parent = parent.parent
                with held_path(self.host / parent):
                    if self.committed_state(self.host / rel) != self.before.get(rel, False):
                        raise ValueError(f"Concurrent workspace change: {self.host / rel}")

    def publish(self, after, changed, backup, undo):
        new_directories = sorted((p for p in changed if p in after and after[p] is None), key=lambda p: len(p.parts))
        files = sorted(p for p in changed if after.get(p) is not None)
        removed = sorted((p for p in changed if p not in after), key=lambda p: -len(p.parts))
        for rel in [*new_directories, *files, *removed]:
            self.check()
            dest = self.host / rel
            with held_path(dest.parent):
                before = self.before.get(rel, False)
                if self.committed_state(dest) != before:
                    raise ValueError(f"Concurrent workspace change: {dest}")
                saved = backup / str(len(undo))
                if isinstance(before, str):
                    with checked_file(dest) as stream, saved.open("xb") as dst:
                        shutil.copyfileobj(stream, dst)
                latest = after.get(rel, False)
                self.apply(dest, latest, self.stage / rel, existing=before is not False)
                undo.append((self, dest, before, latest, saved))

    @staticmethod
    def apply(dest, state, source, existing):
        if state is False:
            if dest.is_dir():
                dest.rmdir()
            else:
                dest.unlink()
        elif state is None:
            dest.mkdir()
        else:
            with tempfile.NamedTemporaryFile(dir=dest.parent, delete=False) as tmp:
                temp = Path(tmp.name)
            try:
                with checked_file(source) as src, temp.open("wb") as dst:
                    shutil.copyfileobj(src, dst)
                if existing:
                    # ReplaceFile preserves the target's security descriptor and file attributes.
                    replace = kernel.ReplaceFileW
                    replace.argtypes = [wintypes.LPCWSTR] * 3 + [wintypes.DWORD, wintypes.LPVOID, wintypes.LPVOID]
                    if not replace(str(dest), str(temp), None, 0, None, None):
                        raise ctypes.WinError(ctypes.get_last_error())
                else:
                    os.rename(temp, dest)
            finally:
                temp.unlink(missing_ok=True)


def publish_all(plans, backup):
    for mount, _, changed in plans:
        mount.preflight(changed)
    backup.mkdir()
    undo = []
    try:
        for mount, after, changed in plans:
            mount.publish(after, changed, backup, undo)
            mount.check()
    except BaseException:
        conflicts = []
        for mount, dest, before, latest, saved in reversed(undo):
            try:
                with held_path(dest.parent):
                    if mount.committed_state(dest) != latest:
                        raise ValueError("The published entry was edited concurrently")
                    mount.apply(dest, before, saved, existing=latest is not False)
            except OSError as failure:
                conflicts.append(f"{dest}: {failure}")
            except ValueError as failure:
                conflicts.append(f"{dest}: {failure}")
        if conflicts:
            raise RuntimeError("Workspace rollback needs review: " + ", ".join(conflicts))
        raise


class GitMetadataMount(Mount):
    """Sparse, explicit metadata for the fixed Git verifier. A Shell never receives this view."""
    def __init__(self, host, stage, writable, excluded, check):
        self.host, self.stage, self.writable = host, stage, writable
        self.excluded, self.check = excluded, check
        self.before, self.observed, self.new_markers = {}, {}, set()
        self.metadata_bytes = 0
        stage.mkdir()

    @staticmethod
    def read_entry(path):
        try:
            info = path.lstat()
        except FileNotFoundError:
            return False
        if info.st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT:
            raise ValueError(f"Linked Git metadata: {path}")
        if stat.S_ISDIR(info.st_mode):
            return None
        with checked_file(path) as source:
            # Configuration is parsed in memory. A malformed marker pointing at a large data file fails closed.
            if os.fstat(source.fileno()).st_size > 16 << 20:
                raise ValueError("Git metadata file exceeds the 16 MiB verification limit")
            return source.read()

    def capture(self, path):
        self.check()
        rel = path.relative_to(self.host)
        if any(path.is_relative_to(hole) for hole in self.excluded):
            raise PermissionError("Git metadata is inside an excluded path")
        if path not in self.observed:
            if path == self.host:
                with held_path(path):
                    self.observed[path] = None
            else:
                parent = self.capture(path.parent)
                if parent is False:
                    return False
                if parent is not None:
                    raise ValueError("Git metadata parent is not a directory")
                with held_path(path.parent):
                    value = self.read_entry(path)
                self.observed[path] = value
                if value is None:
                    (self.stage / rel).mkdir()
                    self.before[rel] = None
                elif value is not False:
                    self.metadata_bytes += len(value)
                    if self.metadata_bytes > 64 << 20:
                        raise ValueError("Git metadata exceeds the 64 MiB snapshot limit")
                    self.set_file(path, value)
        return self.observed[path]

    def set_file(self, path, data):
        rel = path.relative_to(self.host)
        (self.stage / rel).write_bytes(data)
        self.before[rel] = hashlib.sha256(data).hexdigest()

    def changes(self):
        # Recheck even unchanged config files and absent markers: the verdict belongs to this observed state.
        for path, seen in self.observed.items():
            self.check()
            with held_path(path if path == self.host else path.parent):
                if self.read_entry(path) != seen:
                    raise ValueError(f"Concurrent Git metadata change: {path}")
        after, changed = super().changes()
        if any(not any((self.host / item).is_relative_to(marker) for marker in self.new_markers) for item in changed):
            raise PermissionError("Git verification attempted to change existing metadata")
        return after, changed
