"""Phase timing and child-process evidence for the isolated release benchmark."""
import hashlib
import json
import os
import platform
import signal
import subprocess
import threading
import sys
import time
import uuid
from contextlib import contextmanager
from pathlib import Path

ENV_ALLOWLIST = (
    "PATH", "JAVA_HOME", "ANDROID_HOME", "REDUCTION_WINDOWS_JAVA_HOME", "REDUCTION_WINDOWS_JAVA_RUNTIME",
    "REDUCTION_MODEL_CACHE", "TZ", "LANG", "LC_ALL",
)


def _digest(value):
    return hashlib.sha256(value.encode("utf-8", "surrogateescape")).hexdigest()


def environment_identity(environ=None):
    environ = os.environ if environ is None else environ
    return {name: (_digest(environ[name]) if name in environ else None) for name in ENV_ALLOWLIST}


class TimingError(Exception):
    pass


class Timing:
    def __init__(self, evidence_dir, *, candidate=None, source=None, recipe=None, clock=None,
                 wall_clock=None, environ=None, run_id=None):
        self.evidence_dir = Path(evidence_dir).resolve()
        self.evidence_dir.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
        try:
            os.mkdir(self.evidence_dir, 0o700)
        except FileExistsError as error:
            raise TimingError("Evidence directory already exists") from error
        self.run_id = run_id or uuid.uuid4().hex
        self.candidate = candidate
        self.source = source
        self.recipe = recipe
        self.clock = clock or time.monotonic
        self.wall = wall_clock or time.time
        self.environ = environ
        self.phases = []
        self.active = {}
        self.children = {}
        self.live = {}
        self.orphans = {}
        self.unproven_groups = set()
        self.reserved = {"runId","event","name","parent","status","durationSeconds","startUtc","endUtc",
                         "failure","pid","command","exitCode","timedOut","cancelled","clock"}
        self._journal = (self.evidence_dir / "phases.jsonl").open("x", encoding="utf-8")
        self._lock = threading.Lock()
        self._sealed = False
        self._boot_id = self._read_boot_id()
        self._subreaper = self._enable_subreaper()
        self._baseline_children = self._direct_child_identities()

    def _write(self, row):
        with self._lock:
            self._journal.write(json.dumps(row, sort_keys=True, ensure_ascii=False) + "\n")
            self._journal.flush()
            os.fsync(self._journal.fileno())

    @contextmanager
    def phase(self, name, *, parent=None, **fields):
        if self._sealed:
            raise TimingError("Timing receipt is sealed")
        if name in self.active:
            raise TimingError("Phase already active: " + name)
        overlap = self.reserved.intersection(fields)
        if overlap:
            raise TimingError("Phase fields use reserved keys: " + ", ".join(sorted(overlap)))
        start_wall, start = self.wall(), self.clock()
        self.active[name] = start
        row = {"runId": self.run_id, "event": "phase.start", "name": name, "parent": parent,
               "startUtc": start_wall, "clock": start, **fields}
        self._write(row)
        status, failure = "completed", None
        try:
            yield
        except BaseException as error:
            status = "cancelled" if isinstance(error, (KeyboardInterrupt, SystemExit)) else "failed"
            failure = type(error).__name__ + ": " + str(error)
            raise
        finally:
            end = self.clock()
            if end < start:
                status = "failed"
                failure = (failure + "; " if failure else "") + "monotonic_clock_moved_backwards"
                duration = 0.0
            else:
                duration = end - start
            self.active.pop(name, None)
            end_wall = self.wall()
            self.phases.append({"name": name, "parent": parent, "status": status,
                                "durationSeconds": duration, "startUtc": start_wall,
                                "endUtc": end_wall, "failure": failure, **fields})
            self._write({"runId": self.run_id, "event": "phase.end", "name": name, "parent": parent,
                         "status": status, "durationSeconds": duration, "endUtc": end_wall,
                         "failure": failure, **fields})
            if end < start:
                raise TimingError("Monotonic clock moved backwards in phase: " + name)

    def subprocess(self, name, command, *, parent=None, timeout=None, cancel=None, cwd=None,
                   env=None, input_data=None, stdout_path=None, stderr_path=None, append=False):
        if self._sealed:
            raise TimingError("Timing receipt is sealed")
        if name in self.children or any(row.get("name") == name for row in self.live.values()):
            raise TimingError("Child already recorded: " + name)
        stdout_path = Path(stdout_path or self.evidence_dir / (name + ".stdout.log"))
        stderr_path = Path(stderr_path or self.evidence_dir / (name + ".stderr.log"))
        mode = "ab" if append else "wb"
        stdout = stdout_path.open(mode)
        try:
            stderr = stdout if stderr_path == stdout_path else stderr_path.open(mode)
        except BaseException:
            stdout.close()
            raise
        started = self.clock()
        try:
            options = {"cwd": cwd, "env": env, "stdout": stdout, "stderr": stderr,
                       "stdin": subprocess.PIPE if input_data is not None else subprocess.DEVNULL}
            if os.name == "posix":
                options["start_new_session"] = True
            elif os.name == "nt":
                options["creationflags"] = subprocess.CREATE_NEW_PROCESS_GROUP
            child = subprocess.Popen(command, **options)
        except BaseException:
            stdout.close()
            if stderr is not stdout:
                stderr.close()
            raise
        group = os.getpgid(child.pid) if os.name == "posix" else None
        identity = self._proc_row(child.pid) if os.name == "posix" else None
        record = {"runId": self.run_id, "event": "child.start", "name": name, "parent": parent,
                  "pid": child.pid, "processGroup": group, "identity": identity,
                  "command": [str(value) for value in command],
                  "clock": started, "startUtc": self.wall()}
        self.live[child.pid] = record
        self._write(record)
        if os.name == "posix" and (identity is None or not self._subreaper):
            self.unproven_groups.add(name)
        timed_out = cancelled = input_stalled = False
        writer = None
        if input_data is not None:
            def feed():
                try:
                    child.stdin.write(input_data)
                except (BrokenPipeError, OSError):
                    pass
                finally:
                    try: child.stdin.close()
                    except OSError: pass
            writer = threading.Thread(target=feed, daemon=True)
            writer.start()
        abrupt = None
        try:
            deadline = None if timeout is None else started + timeout
            polls = 0
            while True:
                code = child.poll()
                if code is not None:
                    break
                if cancel is not None and cancel.is_set():
                    cancelled = True
                    self._terminate(child, group)
                    break
                if deadline is not None and self.clock() >= deadline:
                    timed_out = True
                    self._terminate(child, group)
                    break
                polls += 1
                if polls % 25 == 0:
                    self._reap_adopted()
                time.sleep(0.02)
            try:
                child.wait(timeout=10)
            except subprocess.TimeoutExpired as error:
                self._write({"runId": self.run_id, "event": "child.unreaped", "name": name,
                             "pid": child.pid, "failure": type(error).__name__})
                raise TimingError("Child did not exit: " + name) from error
        except BaseException as error:
            abrupt = error
            cancelled = isinstance(error, (KeyboardInterrupt, SystemExit))
            self._terminate(child, group)
        finally:
            stdout.close()
            if stderr is not stdout:
                stderr.close()
            if writer is not None:
                writer.join(timeout=2)
                if writer.is_alive():
                    input_stalled = True
                    self._terminate(child, group)
                    writer.join(timeout=2)
        self.live.pop(child.pid, None)
        group_members = self._group_members(group) if group is not None else None
        reparented = self._reparented_orphans(settle=True)
        if group_members is None or reparented is None:
            self.unproven_groups.add(name)
        descendants = sorted(set(group_members or ()) | set(reparented or ()))
        if descendants:
            self.orphans[name] = descendants
        elapsed = self.clock() - started
        result = {"runId": self.run_id, "event": "child.end", "name": name, "parent": parent,
                  "pid": child.pid, "processGroup": group, "exitCode": child.returncode,
                  "timedOut": timed_out, "cancelled": cancelled, "inputStalled": input_stalled,
                  "orphanedDescendants": descendants,
                  "ownershipProven": group_members is not None and reparented is not None,
                  "durationSeconds": elapsed, "stdoutBytes": stdout_path.stat().st_size,
                  "stderrBytes": stderr_path.stat().st_size, "endUtc": self.wall()}
        self.children[name] = result
        self._write(result)
        if abrupt is not None:
            raise abrupt
        if timed_out:
            raise subprocess.TimeoutExpired(command, timeout)
        if cancelled:
            raise KeyboardInterrupt("cancelled: " + name)
        if child.returncode != 0:
            raise subprocess.CalledProcessError(child.returncode, command)
        return subprocess.CompletedProcess(command, child.returncode)

    @staticmethod
    def _terminate(child, group=None):
        try:
            if os.name == "posix" and group is not None:
                os.killpg(group, signal.SIGTERM)
            else:
                child.terminate()
            child.wait(timeout=5)
        except (subprocess.TimeoutExpired, ProcessLookupError):
            try:
                if os.name == "posix" and group is not None:
                    os.killpg(group, signal.SIGKILL)
                else:
                    child.kill()
            except ProcessLookupError:
                pass
            child.wait(timeout=5)

    def seal(self, *, required, identity=None, status=None):
        if self._sealed:
            raise TimingError("Timing receipt is sealed")
        if self.active:
            raise TimingError("Phases still active: " + ", ".join(sorted(self.active)))
        if self.live:
            raise TimingError("Children still active: " + ", ".join(str(row.get("name")) for row in self.live.values()))
        missing = [name for name in required if not any(row["name"] == name and row["status"] == "completed"
                                                        for row in self.phases)]
        failed_phases = [row["name"] for row in self.phases if row["status"] != "completed"]
        failed_children = [name for name, row in self.children.items()
                           if row.get("exitCode") != 0 or row.get("timedOut") or row.get("cancelled")
                           or row.get("inputStalled")]
        reparented = self._reparented_orphans()
        if reparented is None:
            self.unproven_groups.add("seal")
            reparented = []
        orphans = dict(self.orphans)
        if reparented:
            orphans["reparented"] = sorted(set(orphans.get("reparented", ())) | set(reparented))
        computed = status or ("failed" if (missing or failed_phases or failed_children or orphans or self.unproven_groups) else "passed")
        if computed == "passed" and (missing or failed_phases or failed_children or orphans or self.unproven_groups):
            raise TimingError("Cannot seal passed with missing, failed, unexited, or unproven work")
        if status is None and missing:
            raise TimingError("Cannot seal passed with missing phases: " + ", ".join(missing))
        identity = dict(identity or {})
        identity.setdefault("candidate", self.candidate)
        identity.setdefault("source", self.source)
        identity.setdefault("recipe", self.recipe)
        receipt = {
            "schema": 1, "runId": self.run_id, "status": computed,
            "candidate": identity.get("candidate"), "source": identity.get("source"),
            "recipe": identity.get("recipe"), "identity": identity,
            "missingPhases": missing, "failedPhases": failed_phases,
            "failedChildren": failed_children, "orphanedDescendants": orphans,
            "unprovenProcessOwnership": sorted(self.unproven_groups),
            "phases": self.phases,
            "children": self.children,
            "environment": environment_identity(self.environ),
            "platform": {"system": platform.system(), "release": platform.release(),
                         "machine": platform.machine(), "python": sys.version.split()[0]},
            "osFileCache": "not_flushed_by_harness",
        }
        target = self.evidence_dir / "receipt.json"
        data = json.dumps(receipt, sort_keys=True, ensure_ascii=False, indent=2) + "\n"
        with os.fdopen(os.open(target, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as out:
            out.write(data)
        self._sealed = True
        return receipt

    @staticmethod
    def _read_boot_id():
        try:
            return Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        except OSError:
            return None

    @staticmethod
    def _enable_subreaper():
        if not sys.platform.startswith("linux") or not Path("/proc/self/stat").is_file():
            return False
        try:
            import ctypes
            return ctypes.CDLL(None, use_errno=True).prctl(36, 1, 0, 0, 0) == 0
        except Exception:
            return False

    def _proc_row(self, pid):
        try:
            fields = Path("/proc", str(pid), "stat").read_text().rsplit(")", 1)[1].split()
            return {"pid": int(pid), "state": fields[0], "ppid": int(fields[1]),
                    "processGroup": int(fields[2]), "session": int(fields[3]),
                    "startTicks": int(fields[19]), "bootId": self._boot_id}
        except (OSError, ValueError, IndexError):
            return None

    def _proc_table(self):
        try:
            entries = os.listdir("/proc")
        except OSError:
            return None
        rows = {}
        for entry in entries:
            if entry.isdigit():
                row = self._proc_row(int(entry))
                if row is not None:
                    rows[row["pid"]] = row
        return rows

    def _direct_child_identities(self):
        table = self._proc_table()
        if table is None:
            return None
        me = os.getpid()
        return {(row["pid"], row["startTicks"], row["bootId"]) for row in table.values()
                if row["ppid"] == me and row["state"] != "Z"}

    def _reap_adopted(self):
        """As a subreaper this process inherits every orphan below it; reap the dead ones.

        Unreaped zombies look alive to their old ancestors (a JVM's ProcessHandle.isAlive is true for a
        zombie), so a process tree that has exited would otherwise keep looking alive. Children started
        through subprocess() are left to their Popen.
        """
        if not self._subreaper:
            return
        table = self._proc_table()
        if table is None:
            return
        me = os.getpid()
        for row in table.values():
            if row["ppid"] == me and row["state"] == "Z" and row["pid"] not in self.live:
                try:
                    os.waitpid(row["pid"], os.WNOHANG)
                except ChildProcessError:
                    pass

    def _reparented_orphans(self, settle=False):
        self._reap_adopted()
        if os.name != "posix" or self._baseline_children is None:
            return None
        me = os.getpid()
        known = set(self._baseline_children)
        for row in self.live.values():
            ident = row.get("identity")
            if ident:
                known.add((ident["pid"], ident["startTicks"], ident["bootId"]))
        for attempt in range(4):
            table = self._proc_table()
            if table is None:
                return None
            found = []
            for row in table.values():
                if row["pid"] == me or row["state"] == "Z" or row["ppid"] != me:
                    continue
                ident = (row["pid"], row["startTicks"], row["bootId"])
                if ident not in known:
                    found.append(row["pid"])
            if found or not settle or attempt == 3:
                return sorted(found)
            time.sleep(0.01)
        return []

    def _group_members(self, group):
        if os.name != "posix" or group is None:
            return None
        table = self._proc_table()
        if table is None:
            return None
        return sorted(row["pid"] for row in table.values()
                      if row["processGroup"] == group and row["state"] != "Z")

    def close(self):
        self._journal.close()
