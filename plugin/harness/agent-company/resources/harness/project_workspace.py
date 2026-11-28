"""Host-side, private-baseline Git checkouts for scoped Reduction write tasks.

stdin/stdout carry one JSON request/result. The caller owns the checkout parent,
and grants the staff write access only inside its checkout and receipt folder.
prepare -> seal -> merge. A reviewer receives the seal returned by the host.
The host serializes merges per project. Each file is published atomically;
the journal allows a stopped multi-file merge to resume without reapplying edits.
"""
import contextlib
import ctypes
import errno
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import time
import uuid


class Refused(ValueError):
    pass


class NotProject(Refused):
    pass


def require(ok, message):
    if not ok:
        raise Refused(message)


def encoded(value):
    return json.dumps(value, ensure_ascii=True, sort_keys=True, separators=(",", ":")).encode()


def digest(data):
    return hashlib.sha256(data).hexdigest()


def io_path(path, recursive=False):
    """Windows APIs may still impose MAX_PATH on a long copied working tree."""
    text = str(path)
    if os.name == "nt" and (len(text) >= 235 or recursive) and not text.startswith("\\\\?\\"):
        if text.startswith("\\\\"):
            return Path("\\\\?\\UNC\\" + text[2:])
        return Path("\\\\?\\" + text)
    return path


def atomic_json(path, data):
    fd, tmp = tempfile.mkstemp(dir=path.parent, prefix=".json-")
    try:
        with os.fdopen(fd, "wb") as out:
            out.write(encoded(data))
            out.flush()
            os.fsync(out.fileno())
        os.replace(tmp, path)
    finally:
        Path(tmp).unlink(missing_ok=True)


def plain(path, directory=False):
    """Reject redirected components, including Windows directory junctions."""
    info = io_path(path).lstat()
    if stat.S_ISLNK(info.st_mode) or getattr(info, "st_file_attributes", 0) & 0x400:
        raise Refused(f"Linked path: {path}")
    if directory:
        require(stat.S_ISDIR(info.st_mode), f"Expected directory: {path}")
    else:
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1, f"Expected independent regular file: {path}")
    return info


def absolute(value):
    p = Path(value).expanduser()
    require(p.is_absolute() and ".." not in p.parts, f"Expected absolute path: {value}")
    require(os.path.normcase(str(p.resolve(strict=False))) == os.path.normcase(str(p)),
            f"Expected canonical path: {p}")
    return p


def within(path, parent):
    return path == parent or parent in path.parents


def relative_name(raw):
    require(isinstance(raw, str) and raw and "\\" not in raw, f"Ambiguous filename: {raw!r}")
    parts = raw.split("/")
    for part in parts:
        require(part not in ("", ".", "..") and not part.endswith((" ", ".")) and
                not re.search(r'[:*?"<>|\x00-\x1f]', part) and
                not re.fullmatch(r"(?:CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|(?:COM|LPT)[1-9¹²³])",part.split(".")[0].rstrip(),re.I)
                and part.casefold() != ".git" and not re.fullmatch(r"\.?git~[0-9]+", part, re.I)
                and not part.startswith(".reduction-merge-"), f"Invalid project filename: {raw!r}")
    return raw


def child(root, name, create=False):
    parts = relative_name(name).split("/")
    folder = root
    plain(folder, directory=True)
    for part in parts[:-1]:
        folder = folder / part
        if create:
            io_path(folder).mkdir(exist_ok=True)
        if os.path.lexists(io_path(folder)):
            plain(folder, directory=True)
    return io_path(folder / parts[-1])


def git(root, *args, data=None, allowed=(0,), isolated=False):
    env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
    env.update(GIT_TERMINAL_PROMPT="0", GIT_OPTIONAL_LOCKS="0", GIT_AUTHOR_NAME="Reduction", GIT_COMMITTER_NAME="Reduction",
               GIT_AUTHOR_EMAIL="workspace@localhost", GIT_COMMITTER_EMAIL="workspace@localhost")
    if isolated:
        env.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull)
    cmd = [os.environ.get("REDUCTION_GIT") or "git", "-c", "core.fsmonitor=false", "-c", "core.untrackedCache=false","-c","core.longpaths=true",
           "-c", "safe.directory=" + root.as_posix(), "-C", str(root), *args]
    result = subprocess.run(cmd, input=data, capture_output=True, env=env)
    if result.returncode not in allowed:
        raise Refused(f"git {args[0]}: {result.stderr.decode('utf-8', 'replace').strip()[:500]}")
    return result.stdout


def split_names(data):
    return [x.decode("utf-8") for x in data.split(b"\0") if x]


def ignored(project, names):
    if not names:
        return set()
    values = b"\0".join(n.encode("utf-8") for n in names) + b"\0"
    return {n.rstrip("/") for n in split_names(git(project, "check-ignore", "--no-index", "-z",
                                                   "--stdin", data=values, allowed=(0, 1)))}


def read_file(path, store=None):
    path = io_path(path)
    if not os.path.lexists(path):
        return None
    before = plain(path)
    state = hashlib.sha256()
    fd = None
    temporary = None
    if store is not None:
        fd, temporary = tempfile.mkstemp(dir=store)
    try:
        with contextlib.ExitStack() as stack:
            dest = stack.enter_context(os.fdopen(fd, "wb")) if fd is not None else None
            with open(path, "rb", opener=lambda n, flags: os.open(n, flags | getattr(os, "O_NOFOLLOW", 0))) as src:
                inside = os.fstat(src.fileno())
                require(os.path.samestat(before, inside), f"Changed while opening: {path}")
                while block := src.read(1 << 20):
                    state.update(block)
                    if dest is not None:
                        dest.write(block)
                after = os.fstat(src.fileno())
            require(os.path.samestat(before, plain(path)) and before.st_size == after.st_size
                    and before.st_mtime_ns == after.st_mtime_ns, f"Changed while reading: {path}")
        sha = state.hexdigest()
        if store is not None and not (store / sha).exists():
            os.replace(temporary, store / sha)
        return [sha, bool(before.st_mode & stat.S_IXUSR) if os.name != "nt" else False]
    finally:
        if temporary:
            Path(temporary).unlink(missing_ok=True)


def check_project(project):
    require(all(part.casefold() != ".git" for part in project.parts), "Git metadata is not a task directory")
    try:
        git_entry = (project / ".git").lstat()
    except FileNotFoundError:
        require(not ((project / "HEAD").is_file() and (project / "objects").is_dir()), "Bare Git repository")
        raise NotProject("Project directory is not the Git working-tree root")
    plain(project / ".git", directory=stat.S_ISDIR(git_entry.st_mode))
    top = os.fsdecode(git(project, "rev-parse", "--show-toplevel").rstrip(b"\r\n"))
    require(Path(top).resolve() == project, "Project must be the Git working-tree root")
    gitdir = Path(os.fsdecode(git(project,"rev-parse","--absolute-git-dir").rstrip(b"\r\n"))).resolve()
    return [[info.st_dev,info.st_ino] for info in (plain(project,True),plain(gitdir,True))]


def baseline(project, blobs, file_modes):
    entries = set(split_names(git(project, "ls-files", "--cached", "--others", "--exclude-standard", "-z")))
    # A committed local file may have acquired a privacy exclusion since it was added.
    entries -= ignored(project, entries)
    files = {}
    for name in sorted(entries):
        path = child(project, name)
        item = read_file(path, blobs)
        if item is not None:
            files[name] = item
            file_modes[name] = plain(path).st_mode
    return files


def checkout_files(project, workspace, base, store=None):
    """Walk ourselves; never execute Git with staff-owned config, filters or hooks."""
    files = {}
    recorded_dirs = {parent.as_posix() for name in base for parent in Path(name).parents}
    folders = [("", workspace)]
    while folders:
        children = {}
        for prefix, folder in folders:
            with os.scandir(io_path(folder)) as listing:
                for entry in listing:
                    name = prefix + entry.name
                    if name == ".git":
                        continue
                    relative_name(name)
                    directory = entry.is_dir(follow_symlinks=False)
                    children[name] = (Path(entry.path), directory)
        new = [name + ("/" if entry[1] else "") for name, entry in children.items()
               if name not in base and name not in recorded_dirs]
        skip = ignored(project, new)
        folders = []
        for name, (path, directory) in children.items():
            if name in skip:
                continue
            if directory:
                plain(path, directory=True)
                folders.append((name + "/", path))
            else:
                files[name] = read_file(path, store)
                require(files[name] is not None, f"File disappeared during inspection: {name}")
    return files


def scopes(project, raw):
    require(isinstance(raw, list) and raw, "Write scope is required")
    result = set()
    for name in raw:
        require(isinstance(name, str) and name.strip(), "Invalid scope")
        name = re.sub(r"[:：][1-9]\d*(?:-[1-9]\d*)?$", "", name.strip()).replace("\\", "/").rstrip("/")
        name = name.removeprefix("./")
        path = Path(name)
        require(".." not in path.parts, f"Invalid scope: {name}")
        if path.is_absolute():
            require(within(path, project), f"Scope outside project: {name}")
            name = path.relative_to(project).as_posix()
        result.add("." if name == "." else relative_name(name))
    return sorted(result)


class ScopeRefused(Refused):
    def __init__(self, reason, message):
        super().__init__(message)
        self.reason = reason


def resolve_scope(project, declarations, grants):
    """Resolve project file patterns once, before conflict detection and workspace preparation."""
    selected = set()
    for declaration in declarations:
        require(isinstance(declaration, str), "Invalid scope")
        name = declaration.strip().replace("\\", "/").removeprefix("./")
        if "*" not in name and "?" not in name:
            selected.update(scopes(project, [declaration]))
            continue
        # Check every path component before passing the pattern to Git's glob pathspec parser.
        relative_name(name.replace("*", "x").replace("?", "x"))
        matches = set(split_names(git(project, "ls-files", "--cached", "--others", "--exclude-standard",
                                      "-z", "--", ":(glob)" + name)))
        matches -= ignored(project, matches)
        files = []
        for match in sorted(matches):
            path = child(project, match)
            if os.path.lexists(path):
                plain(path)
                if not can_write(path, grants):
                    raise ScopeRefused("SCOPE_NOT_WRITABLE", f"Matched file is read-only: {match}")
                files.append(match)
        if not files:
            raise ScopeRefused("SCOPE_PATTERN_EMPTY", f"No eligible project files match: {name}")
        selected.update(files)
    return sorted(selected)


def writable(project, name, scope, grants):
    path = project / name
    require(any(within(path, project / s) for s in scope), f"Outside declared scope: {name}")
    require(can_write(path,grants), f"Read-only path: {name}")


def can_write(path, grants):
    matches = [(len(root.parts), write) for root, write in grants if within(path, root)]
    return bool(matches) and max(matches)[1]


@contextlib.contextmanager
def lock(path, shared=False):
    """A crashed process drops its OS lock. Wait explicitly on NT and Unix."""
    if os.path.lexists(path):
        plain(path)
    with path.open("a+b") as stream:
        if os.name == "nt":
            import msvcrt
            from ctypes import wintypes
            class Overlapped(ctypes.Structure):
                _fields_ = [("internal",ctypes.c_size_t),("internalHigh",ctypes.c_size_t),
                            ("offset",wintypes.DWORD),("offsetHigh",wintypes.DWORD),("event",wintypes.HANDLE)]
            library = ctypes.WinDLL("kernel32", use_last_error=True)
            get_lock = library.LockFileEx
            get_lock.argtypes = [wintypes.HANDLE,wintypes.DWORD,wintypes.DWORD,wintypes.DWORD,wintypes.DWORD,
                                 ctypes.POINTER(Overlapped)]
            drop_lock = library.UnlockFileEx
            drop_lock.argtypes = [wintypes.HANDLE,wintypes.DWORD,wintypes.DWORD,wintypes.DWORD,
                                  ctypes.POINTER(Overlapped)]
            handle = msvcrt.get_osfhandle(stream.fileno())
            overlap = Overlapped()
            def try_acquire():
                if get_lock(handle,1 if shared else 3,0,1,0,ctypes.byref(overlap)):
                    return True
                error = ctypes.get_last_error()
                if error == 33:  # ERROR_LOCK_VIOLATION
                    return False
                raise ctypes.WinError(error)
            def release():
                if not drop_lock(handle,0,1,0,ctypes.byref(overlap)):
                    raise ctypes.WinError(ctypes.get_last_error())
        else:
            import fcntl
            def try_acquire():
                try:
                    fcntl.flock(stream.fileno(), (fcntl.LOCK_SH if shared else fcntl.LOCK_EX) | fcntl.LOCK_NB)
                    return True
                except BlockingIOError:
                    return False
            def release():
                fcntl.flock(stream.fileno(),fcntl.LOCK_UN)
        until = time.monotonic() + 120
        while not try_acquire():
            require(time.monotonic()<until, f"Another host operation still holds {path.name} after 120s; retry this attempt")
            time.sleep(.1)
        try:
            yield
        finally:
            release()


def put_blob(blobs, record, path, previous_mode=None, durable=True):
    path = io_path(path)
    sha, executable = record
    src = io_path(blobs / sha)
    plain(src)
    check = hashlib.sha256()
    with src.open("rb") as input_file, path.open("xb") as out:
        while block := input_file.read(1 << 20):
            check.update(block)
            out.write(block)
        if durable:
            out.flush()
            os.fsync(out.fileno())
    require(check.hexdigest()==sha,"Corrupt host snapshot blob")
    if os.name != "nt":
        perms = (previous_mode & 0o666) if previous_mode is not None else 0o644
        execution = ((previous_mode & 0o111) or 0o111) if previous_mode is not None else 0o111
        path.chmod(perms | (execution if executable else 0))


def diff(base, current):
    return {name: [base.get(name), current.get(name)] for name in sorted(base.keys() | current.keys())
            if base.get(name) != current.get(name)}


def replace_and_keep(target, replacement, previous):
    """Atomically replace an existing file while retaining the actual displaced inode."""
    if os.name == "nt":
        library = ctypes.WinDLL("kernel32", use_last_error=True)
        replace = library.ReplaceFileW
        replace.argtypes = [ctypes.c_wchar_p, ctypes.c_wchar_p, ctypes.c_wchar_p,
                            ctypes.c_uint32, ctypes.c_void_p, ctypes.c_void_p]
        if not replace(str(target),str(replacement),str(previous),0,None,None):
            raise ctypes.WinError(ctypes.get_last_error())
    else:
        libc = ctypes.CDLL(None, use_errno=True)
        swap = getattr(libc,"renameat2",None)
        require(swap is not None, "Atomic file exchange is unavailable on this host")
        if swap(-100,os.fsencode(target),-100,os.fsencode(replacement),2) != 0:
            error = ctypes.get_errno()
            # DrvFs cannot implement Linux RENAME_EXCHANGE. Use the same
            # Windows replacement primitive through its ordinary .NET binding.
            if error in (errno.EINVAL,errno.EOPNOTSUPP,errno.ENOSYS) and "microsoft" in os.uname().release.lower():
                folder = subprocess.check_output(["wslpath","-w",str(target.parent)]).decode().strip()
                require(re.match(r"^[A-Za-z]:\\",folder), "Filesystem does not support atomic file exchange")
                paths = [folder + "\\" + p.name for p in (replacement,target,previous)]
                paths = ["\\\\?\\" + p if len(p)>=235 else p for p in paths]
                command = os.environ.get("REDUCTION_POWERSHELL") or "powershell.exe"
                script = "$ErrorActionPreference='Stop';$p=ConvertFrom-Json ([Console]::In.ReadToEnd());[IO.File]::Replace($p[0],$p[1],$p[2],$true)"
                proc = subprocess.run([command,"-NoProfile","-NonInteractive","-Command",script],
                                      input=encoded(paths),capture_output=True)
                require(proc.returncode==0, "Windows atomic file exchange failed: " +
                        proc.stderr.decode("utf-8","replace").strip()[:500])
                return
            raise OSError(error,"Atomic file exchange failed",str(target))
        os.replace(replacement,previous)


def create_no_replace(source, target):
    # A concurrent editor creating the destination gets EEXIST protection.
    os.link(source,target)
    source.unlink()


def residue(path, nonce, index):
    prefix = path.parent / f".reduction-merge-{nonce}-{index}"
    return tuple(Path(str(prefix) + suffix) for suffix in (".new",".old",".writing"))


def exists(path):
    return os.path.lexists(io_path(path))


def recover_exchange(path, new, old, after):
    # A crash may interrupt either the link + unlink for a new file, or the
    # Linux exchange + move of the displaced inode. Inspect before touching it.
    if not exists(new):
        return
    if exists(path) and os.path.samefile(new,path):
        new.unlink()
    elif read_file(new) != after:
        require(not exists(old), f"Ambiguous merge journal: {new}")
        os.rename(new,old)


def restore_previous(path, new, old, after):
    """Restore displaced contents on failure; keep both versions on an external conflict."""
    if not exists(old):
        return
    current = read_file(path)
    actual_old = read_file(old)
    if current == actual_old:
        old.unlink()
    elif current is None:
        create_no_replace(old,path)
    elif current == after:
        # Save the replaced version until we know that an editor did not win the race.
        require(not exists(new), f"Unexpected staging file: {new}")
        replace_and_keep(path,old,new)
        if read_file(new) != after:
            raise Refused(f"Concurrent edit retained at {new}; inspect {path}")
        new.unlink()
    else:
        raise Refused(f"Concurrent edits retained at {path} and {old}; resolve manually")


def sync_directory(path):
    if os.name != "nt":
        fd = os.open(path,os.O_RDONLY | getattr(os,"O_DIRECTORY",0))
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


def merge(project, statefile, state, blobs):
    changes = state["changes"]
    resume = state["phase"] == "merging"
    nonce = state.get("transaction") or uuid.uuid4().hex
    operations = []
    for i,(name,(before,after)) in enumerate(changes.items()):
        path = child(project,name)
        new,old,writing = residue(path,nonce,i)
        if resume:
            recover_exchange(path,new,old,after)
        else:
            require(not any(exists(f) for f in (new,old,writing)), f"Merge staging collision: {name}")
        operations.append((name,path,before,after,new,old,writing))

    def check(op):
        name,path,before,after,new,old,writing = op
        child(project,name)
        current = read_file(path)
        if exists(old) and read_file(old) != before:
            restore_previous(path,new,old,after)
            raise Refused(f"Source changed during replacement: {name}")
        if current == before:
            return True
        if resume and current == after and name in state.get("started",[]):
            return False
        raise Refused(f"Source conflict: {name}")

    try:
        for op in operations:
            check(op)
        if not resume:
            state.update(phase="merging",transaction=nonce,started={},createdDirs=[])
            atomic_json(statefile,state)
        for op in operations:
            name,path,before,after,new,old,writing = op
            if not check(op):
                continue
            folder = project
            for part in name.split("/")[:-1]:
                folder = folder / part
                if not exists(folder):
                    try:
                        io_path(folder).mkdir()
                    except FileExistsError:
                        pass
                    else:
                        state["createdDirs"].append(folder.relative_to(project).as_posix())
                        atomic_json(statefile,state)
                plain(folder,directory=True)
            if after is not None and not exists(new):
                if exists(writing):
                    plain(writing)
                    writing.unlink()
                mode = plain(path).st_mode if before is not None else None
                put_blob(blobs,after,writing,mode)
                os.replace(writing,new)
            if name not in state["started"]:
                if after is None:
                    identity = []
                else:
                    info = plain(new)
                    identity = [info.st_dev,info.st_ino]
                state["started"][name] = identity
                atomic_json(statefile,state)
            if not check(op):
                continue
            if before is None:
                create_no_replace(new,path)
            elif after is None:
                os.rename(path,old)
            else:
                require(not exists(old), f"Previous replacement still in progress for {name}")
                replace_and_keep(path,new,old)
            if exists(old) and read_file(old) != before:
                restore_previous(path,new,old,after)
                raise Refused(f"Source changed during replacement: {name}")
            require(read_file(path)==after, f"Canonical write verification failed: {name}")
            sync_directory(path.parent)
        for name,path,_,after,*rest in operations:
            child(project,name)
            require(read_file(path)==after, f"Changed before merge completed: {name}")
        state.update(phase="merged")
        atomic_json(statefile,state)
    except (Refused,OSError):
        if state["phase"] == "merging":
            for name,path,before,after,new,old,writing in reversed(operations):
                child(project,name)
                recover_exchange(path,new,old,after)
                if exists(old):
                    restore_previous(path,new,old,after)
                elif before is None and name in state["started"] and read_file(path)==after:
                    # A non-cooperating editor can create identical bytes after preflight.
                    # Only retract the actual inode our create operation published.
                    info = plain(path)
                    if state["started"][name] != [info.st_dev,info.st_ino]:
                        continue
                    os.rename(path,old)
                    if read_file(old) != after:
                        create_no_replace(old,path)
                        raise Refused(f"Source changed during rollback: {name}")
                    old.unlink()
            for dirname in reversed(state["createdDirs"]):
                folder = child(project,dirname)
                if exists(folder):
                    plain(folder,directory=True)
                    try:
                        folder.rmdir()
                    except OSError:
                        if not any(folder.iterdir()):
                            raise
            state.update(phase="sealed")
            atomic_json(statefile,state)
        raise
    finally:
        if state["phase"] in ("merged","sealed"):
            for name,path,before,after,new,old,writing in operations:
                child(project,name)
                for f,expected in ((new,after),(old,before)):
                    if exists(f) and read_file(f)==expected:
                        f.unlink()


def host_lock(resource, kind, shared=False):
    # Two attempts can live under different checkout parents. They must still
    # serialize publication into the same canonical working tree.
    locks = absolute(os.environ.get("REDUCTION_WORKSPACE_LOCK_DIR") or
                     (Path.home() / ".local" / "share" / "reduction" / "workspace-locks"))
    locks.mkdir(mode=0o700,parents=True,exist_ok=True)
    plain(locks,directory=True)
    key = digest(os.fsencode(os.path.normcase(str(resource))))
    return lock(locks / (kind + "-" + key + ".lock"),shared)


def tree_identity(path):
    info = plain(path,directory=True)
    return [info.st_dev,info.st_ino]


def remove_owned_tree(path):
    """Only clean a known host-owned root. Never descend into mounted volumes."""
    plain(path,directory=True)
    if sys.platform.startswith("linux"):
        for line in Path("/proc/self/mountinfo").read_text().splitlines():
            fields = line.split()
            mount = Path(re.sub(r"\\([0-7]{3})", lambda m:chr(int(m[1],8)), fields[4]))
            require(not within(mount,path), f"Mounted directory retained: {mount}")
    def remove_readonly(func, raw, exc):
        if os.name != "nt" or not isinstance(exc[1],PermissionError) or func not in (os.unlink,os.remove,os.rmdir):
            raise exc[1]
        entry = Path(raw)
        info = entry.lstat()
        plain(entry,directory=stat.S_ISDIR(info.st_mode))
        entry.chmod(info.st_mode | stat.S_IWRITE)
        func(raw)
    shutil.rmtree(io_path(path,recursive=True),onerror=remove_readonly)


def cleanup_merged(project, work, meta, state):
    """Preserve a changed/replaced checkout. Retry interrupted cleanup from the tombstone."""
    if state.get("cleaned"):
        return "cleaned"
    retired = meta / "checkout.retired"
    try:
        if exists(work):
            if tree_identity(work) != state["checkoutIdentity"]:
                return "kept_replacement"
            require(not exists(retired), "Unexpected retired checkout; retained both directories")
            actual = diff(state["base"],checkout_files(project,work,state["base"]))
            if actual != state["changes"]:
                return "kept_modified"
            work.rename(retired)
        if exists(retired):
            require(tree_identity(retired)==state["checkoutIdentity"], "Retired checkout identity differs")
            remove_owned_tree(retired)
        blobs = meta / "blobs"
        if exists(blobs):
            remove_owned_tree(blobs)
        compact = {k:state[k] for k in ("project","workspace","projectIdentity","scope","seal","phase")}
        compact["cleaned"] = True
        atomic_json(meta / "state.json",compact)
        return "cleaned"
    except (OSError,Refused) as error:
        return f"cleanup_pending: {error}"


def prepare(project, work, meta, state, scope, grants, identity):
    if state is not None and state["phase"] != "preparing":
        require(state["phase"] in ("prepared","sealed","merged"), "Attempt is merging")
        if not work.exists() and state["phase"] == "prepared":
            (meta / "checkout.pending").rename(work)
        if state["phase"]!="merged":
            plain(work, directory=True)
        return state["phase"]
    require(not os.path.lexists(work), "An unregistered checkout already exists")
    if state is None:
        meta.mkdir(mode=0o700,exist_ok=True)
        state = dict(project=str(project),workspace=str(work),scope=scope,projectIdentity=identity,
                     grants=[[str(path),mode] for path,mode in grants],phase="preparing")
        atomic_json(meta/"state.json",state)
    blobs = meta / "blobs"
    stage = meta / "checkout.pending"
    for owned in (blobs,stage):
        if exists(owned):
            remove_owned_tree(owned)
    blobs.mkdir(mode=0o700)
    stage.mkdir()
    file_modes = {}
    with host_lock(project,"project",shared=True):
        base = baseline(project, blobs, file_modes)
    for name, record in base.items():
        put_blob(blobs, record, child(stage, name, create=True),file_modes[name],durable=False)
    git(stage,"init","-q","--template=",isolated=True)
    git(stage,"config","core.autocrlf","false",isolated=True)
    if os.name=="nt":
        git(stage,"config","core.longpaths","true",isolated=True)
    git(stage,"add","--force","--all","--",".",isolated=True)
    git(stage,"-c","commit.gpgsign=false","commit","--allow-empty","-qm","Reduction working-tree baseline",isolated=True)
    state.update(checkoutIdentity=tree_identity(stage),base=base,phase="prepared")
    atomic_json(meta / "state.json",state)
    stage.rename(work)
    return "prepared"


def run(request):
    project, work = (absolute(request[k]) for k in ("project","workspace"))
    home = Path.home()
    control = [home / ".config/reduction", home / ".local/share/reduction", home / ".local/share/reduction-agents",
               home / ".codex", home / ".local/lib/reduction"]
    for key in ("REDUCTION_CONFIG_DIR", "REDUCTION_DATA_DIR", "REDUCTION_TOOLS_DIR", "REDUCTION_CODEX_HOME"):
        if os.environ.get(key):
            control.append(Path(os.environ[key]))
    if os.environ.get("LOCALAPPDATA"):
        control.append(Path(os.environ["LOCALAPPDATA"]) / "Reduction")
    for omitted in request["excludedDirectories"]:
        require(not within(Path(omitted).expanduser().resolve(), project), "Directory alias overlaps an independent grant")
    for path in (project, work):
        require(not any(within(path, reserved.resolve()) or within(reserved.resolve(), path) for reserved in control),
                "Task directory overlaps host control files")
    declarations = request["scope"]
    require(isinstance(declarations, list) and declarations, "Write scope is required")
    for name in declarations:
        require(isinstance(name, str), "Invalid scope")
        if any(part.casefold() == ".git" or re.fullmatch(r"\.?git~[0-9]+", part, re.I)
               for part in name.replace("\\", "/").split("/")):
            raise ScopeRefused("GIT_METADATA_SCOPE_DENIED", f"Repository metadata cannot be a Staff write scope: {name}")
    plain(project, directory=True)
    try:
        identity = check_project(project)
    except NotProject as e:
        if request["op"] == "prepare":
            raise
        raise Refused("Canonical repository disappeared") from e
    grants_map = {}
    for item in request["grants"]:
        root, mode = absolute(item["path"]), item["writable"]
        require(type(mode) is bool and root not in grants_map, "Invalid or duplicate grant")
        grants_map[root] = mode
    grants = list(grants_map.items())
    op = request["op"]
    if op == "resolve_scope":
        require(grants_map.get(project) is True, "Project does not have a write grant")
        return dict(ok=True, files=resolve_scope(project, declarations, grants))
    require(op in ("prepare","seal","merge"), "Unknown workspace operation")
    scope = scopes(project, declarations)
    require(not within(project,work) and not within(work,project), "Checkout must be outside project")
    require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,150}",work.name), "Invalid checkout identifier")
    work.parent.mkdir(parents=True,exist_ok=True)
    plain(work.parent, directory=True)
    meta = work.parent / (".reduction-" + work.name)
    with host_lock(work,"attempt"):
        state = None
        statefile = meta / "state.json"
        if os.path.lexists(meta):
            plain(meta, directory=True)
            if statefile.exists():
                plain(statefile)
                state = json.loads(statefile.read_bytes())
                require((state["project"],state["workspace"],state["scope"]) == (str(project),str(work),scope),
                        "Attempt project, checkout or scope changed")
                require(state["projectIdentity"] == identity,"Canonical repository identity changed")
            else:
                require(op=="prepare" and not any(meta.iterdir()),"Unregistered host metadata directory")
        if op == "prepare":
            for name in scope:
                declared = project/name
                require(can_write(declared,grants) or
                        any(mode and within(root,declared) for root,mode in grants),
                        f"Declared scope is read-only: {name}")
            status = prepare(project,work,meta,state,scope,grants,identity)
            return dict(ok=True,workspace=str(work),message=status)
        require(state is not None, "Unknown workspace")
        if op == "merge":
            require(request.get("seal") and request["seal"] == state.get("seal"), "Reviewed seal does not match")
            if state["phase"] == "merged":
                return dict(ok=True,workspace=str(work),seal=state["seal"],message="already_merged",
                            cleanup=cleanup_merged(project,work,meta,state))
            for name in state.get("changes",{}):
                child(project,name)
        blobs = meta / "blobs"
        plain(blobs, directory=True)
        require(tree_identity(work) == state["checkoutIdentity"], "Checkout was replaced")
        changes = diff(state["base"], checkout_files(project,work,state["base"],blobs if op=="seal" else None))
        require(not ignored(project,changes), "A changed path is now ignored in the source project")
        original_grants = [(Path(path),mode) for path,mode in state["grants"]]
        for name in changes:
            writable(project,name,scope,grants)
            writable(project,name,scope,original_grants)
        require(len({os.path.normcase(name) for name in changes}) == len(changes),
                "Case-only renames require an explicit source change")
        seal = digest(encoded([str(project),str(work),scope,changes]))
        if op == "seal":
            require(state["phase"] in ("prepared","sealed"),"Invalid state for seal")
            require(state.get("seal",seal)==seal,"Checkout changed after sealing")
            state.update(phase="sealed",seal=seal,changes=changes)
            atomic_json(statefile,state)
            summary = ", ".join(list(changes)[:10])
            if len(changes)>10:
                summary+=" …"
            return dict(ok=True,message=f"sealed {len(changes)} file(s)" + (": " + summary if summary else ""),
                        workspace=str(work),seal=seal,files=list(changes))
        require(state["phase"] in ("sealed","merging") and seal==state["seal"] and changes==state["changes"],
                "Checkout differs from the reviewed seal")
        with host_lock(project,"project"):
            require(check_project(project)==identity, "Canonical repository identity changed")
            require(not ignored(project,changes), "A changed path is now ignored in the source project")
            merge(project,statefile,state,blobs)
        return dict(ok=True,message="merged",workspace=str(work),seal=seal,files=list(changes),
                    cleanup=cleanup_merged(project,work,meta,state))


if __name__ == "__main__":
    try:
        result = run(json.load(sys.stdin.buffer))
    except NotProject as error:
        result = dict(ok=False,notProject=True,message=str(error))
    except ScopeRefused as error:
        result = dict(ok=False,reason=error.reason,route="Upstream",message=str(error))
    except (OSError, ValueError, KeyError, TypeError) as error:
        result = dict(ok=False,message=str(error))
    print(json.dumps(result,ensure_ascii=True))
