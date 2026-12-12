"""Sparse Git metadata for the fixed Windows Git verifier.

The verifier must never read or enumerate a project's body. It copies only the
repository metadata it is asked about into a private staging directory, rewrites
worktree pointers so they stay inside that copy, and then runs Git there. A Shell
never receives this view.
"""
import contextlib
import ctypes
from ctypes import wintypes
import hashlib
import os
from pathlib import Path
import shutil
import stat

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


class GitMetadataMount:
    """Sparse, explicit metadata for the fixed Git verifier. A Shell never receives this view."""

    def __init__(self, host, stage, writable, excluded, check):
        self.host, self.stage, self.writable = host, stage, writable
        self.excluded, self.check = excluded, check
        self.observed, self.new_markers = {}, set()
        self.metadata_bytes = 0
        stage.mkdir(parents=True, exist_ok=True)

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
                    (self.stage / rel).mkdir(parents=True, exist_ok=True)
                elif value is not False:
                    self.metadata_bytes += len(value)
                    if self.metadata_bytes > 64 << 20:
                        raise ValueError("Git metadata exceeds the 64 MiB snapshot limit")
                    self.set_file(path, value)
        return self.observed[path]

    def set_file(self, path, data):
        rel = path.relative_to(self.host)
        target = self.stage / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)

    def verify(self):
        # Recheck even unchanged config files and absent markers: the verdict belongs to this observed state.
        for path, seen in self.observed.items():
            self.check()
            with held_path(path if path == self.host else path.parent):
                if self.read_entry(path) != seen:
                    raise ValueError(f"Concurrent Git metadata change: {path}")

    def commit_new_markers(self):
        for marker in self.new_markers:
            self.check()
            target = self.host / marker.relative_to(self.host)
            if target.exists():
                raise ValueError(f"Concurrent Git initialization: {target}")
            source = self.stage / marker.relative_to(self.host)
            shutil.copytree(source, target, symlinks=False)
        self.new_markers.clear()
