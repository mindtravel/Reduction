"""Observe one release.sh prepare worker without taking over the channel transaction."""
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import time
import uuid

from release_state import atomic_json, worker_identity


def load(path):
    if path.is_symlink():
        raise ValueError("Linked prepare receipt")
    try:
        return json.loads(path.read_bytes())
    except FileNotFoundError:
        return None


def run_dir(state, channel, version, candidate, run_id):
    if (channel not in ("stable", "beta", "trial") or not re.fullmatch(r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}", version)
            or not re.fullmatch(r"[0-9a-f]{64}", candidate) or not re.fullmatch(r"[0-9a-f]{32}", run_id)):
        raise ValueError("Invalid prepare run identity")
    path = state / "prepare-runs" / channel / version / candidate / run_id
    if path.resolve() != path:
        raise ValueError("Linked prepare receipt directory")
    return path


def latest(state, channel, version=None, candidate=None):
    if version is None:
        path = state / channel / "prepare-run.json"
        if path.parent.resolve() != path.parent:
            raise ValueError("Linked prepare state")
    else:
        path = run_dir(state, channel, version, candidate, "0"*32).parent / "latest.json"
    pointer = load(path)
    if not pointer:
        return None
    if version is not None and (pointer["version"],pointer["candidate"]) != (version,candidate):
        raise ValueError("Candidate prepare pointer changed its target")
    folder = run_dir(state, channel, pointer["version"], pointer["candidate"], pointer["runId"])
    record = load(folder / "run.json")
    if not record or any(record.get(key) != val for key,val in pointer.items()) or record.get("channel") != channel:
        raise ValueError("Prepare pointer does not match its run receipt")
    phase = load(folder / "phase.json") or {}
    record["phase"] = phase.get("phase", "starting")
    if phase.get("stagingDirectory"):
        record["stagingDirectory"] = phase["stagingDirectory"]
    record["workerRunning"] = bool(record.get("workerIdentity") and
                                   worker_identity(record["workerPid"]) == record["workerIdentity"])
    record["supervisorRunning"] = bool(record.get("supervisorIdentity") and
                                       worker_identity(record["supervisorPid"]) == record["supervisorIdentity"])
    if record["outcome"] == "running" and not record["workerRunning"] and not record["supervisorRunning"]:
        record["observedState"] = "unobserved-exit"
    return record


def phase_writer(state, channel, version, candidate):
    folder = run_dir(state, channel, version, candidate, os.environ["REDUCTION_PREPARE_RUN_ID"])
    record = load(folder / "run.json")
    if not record or record["workerPid"] != os.getpid() or record["workerIdentity"] != worker_identity(os.getpid()):
        raise ValueError("Prepare phase does not belong to this worker")
    def mark(phase, staging=None):
        path = folder / "phase.json"
        info = load(path) or {}
        if staging is not None:
            if staging.parent != state/channel or staging.resolve() != staging or not staging.name.startswith(".prepare-"):
                raise ValueError("Invalid private prepare workspace")
            info["stagingDirectory"] = str(staging)
        info.update(phase=phase,at=time.time())
        atomic_json(path,info)
    return mark


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def seal_identity(state, channel, version, candidate):
    path = state / channel / version / "seal.json"
    seal = load(path)
    if not seal or (seal.get("channel"),seal.get("version"),seal.get("candidate")) != (channel,version,candidate):
        return None
    if path.resolve() != path:
        raise ValueError("Linked prepare seal")
    keys = ("candidate","source","manifest","android","windows","windowsMetadata","code")
    checked = {}
    for name in ("android-receipt.json","windows-receipt.json","superagent-deepseek-concurrency.json"):
        receipt = path.parent / name
        if receipt.is_file() and not receipt.is_symlink():
            checked[name] = digest(receipt)
    return {"path":str(path), "sha256":digest(path), "receiptHashes":checked, **{k:seal[k] for k in keys if k in seal}}


def relay(stream, target):
    # The transcript is already on disk if the calling terminal disappears.
    while chunk := stream.read(65536):
        if target:
            try:
                target.write(chunk)
                target.flush()
            except OSError:
                target = None
    return target


def supervise(state, entry, args):
    channel, version, flag, candidate, *options = args
    parsed = []
    while options:
        if len(options) < 2 or options[0] not in ("--minimum-version-code", "--soak-hours"):
            raise ValueError("Expected an explicit prepare candidate")
        parsed.append((options[0], options[1]))
        options = options[2:]
    minimum = [(flag, value) for flag, value in parsed if flag == "--minimum-version-code"]
    if flag != "--candidate" or (minimum and not minimum[0][1].isdigit()):
        raise ValueError("Expected an explicit prepare candidate")
    os.umask(0o077)
    state = state.resolve()
    run_id = uuid.uuid4().hex
    folder = run_dir(state, channel, version, candidate, run_id)
    state.mkdir(mode=0o700,parents=True,exist_ok=True)
    if state.stat().st_uid != os.getuid() or state.stat().st_mode & 0o077:
        raise ValueError("Release state must be user-private")
    # Admit before doctor. The worker also takes the original channels.py transaction lock.
    lockfd = os.open(state / (channel+".prepare.lock"), os.O_CREAT|os.O_RDWR|os.O_NOFOLLOW, 0o600)
    with os.fdopen(lockfd, "r+") as lock:
        try:
            fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError:
            raise ValueError("已有发布正在执行") from None
        previous = latest(state,channel)
        original = latest(state,channel,version,candidate)
        by_id = {r["runId"]:r for r in (previous,original) if r}
        for abandoned in by_id.values():
            if abandoned["outcome"] != "running":
                continue
            if abandoned["workerRunning"] or abandoned["supervisorRunning"]:
                raise ValueError("Previous prepare process is still running")
            prior = run_dir(state,channel,abandoned["version"],abandoned["candidate"],abandoned["runId"])
            observed = load(prior/"run.json")
            observed.update(outcome="interrupted",interruptionObservedAt=time.time(),
                            observedSeal=seal_identity(state,channel,observed["version"],observed["candidate"]))
            atomic_json(prior/"run.json",observed)
        folder.mkdir(mode=0o700,parents=True)
        pointer = state / channel / "prepare-run.json"
        pointer.parent.mkdir(mode=0o700,parents=True,exist_ok=True)
        before = (state/channel/version/"seal.json").is_file()
        pointer_data = {"candidate":candidate,"version":version,"runId":run_id}
        record = {"stage":"prepare","channel":channel,"version":version,"candidate":candidate,"options":options,
                  "runId":run_id,"outcome":"running","workerPid":None,"workerIdentity":None,
                  "supervisorPid":os.getpid(),"supervisorIdentity":worker_identity(os.getpid()),
                  "startedAt":time.time(),"exitCode":None,"unit":os.environ.get("REDUCTION_RELEASE_UNIT"),
                  "entry":str(entry.resolve()),"entrySha256":digest(entry),"stateDirectory":str(state),
                  "host":os.uname().nodename,"python":sys.executable,
                  "stdout":str(folder/"stdout.log"),"stderr":str(folder/"stderr.log"),"runReceipt":str(folder/"run.json")}
        env = {**os.environ, "REDUCTION_PREPARE_RUN_ID":run_id}
        # A lost supervisor before the durable pointer releases EOF rather than starting the worker.
        gate, go = os.pipe()
        script = 'gate=$1; shift; IFS= read -r -u "$gate" ready && [ "$ready" = go ] || exit 125; exec {gate}<&-; entry=$1; shift; . "$entry"; prepare_worker "$@"'
        with contextlib.ExitStack() as stack:
            reader = stack.enter_context(os.fdopen(gate,"rb",buffering=0))
            writer = stack.enter_context(os.fdopen(go,"wb",buffering=0))
            stdout = stack.enter_context((folder/"stdout.log").open("xb",buffering=0))
            stderr = stack.enter_context((folder/"stderr.log").open("xb",buffering=0))
            proc = subprocess.Popen(["bash","-c",script,"release-prepare",str(gate),str(entry),*args],
                                    stdin=subprocess.DEVNULL, stdout=stdout, stderr=stderr, env=env,
                                    pass_fds=(gate,lock.fileno()), start_new_session=True)
            reader.close()
            try:
                record.update(workerPid=proc.pid,workerIdentity=worker_identity(proc.pid),
                              firstWorkerPid=original["firstWorkerPid"] if original else proc.pid,
                              firstRunId=original["firstRunId"] if original else run_id)
                atomic_json(folder/"phase.json",{"phase":"doctor","at":time.time()})
                atomic_json(folder/"run.json",record)
                atomic_json(folder.parent/"latest.json",pointer_data)
                atomic_json(pointer,pointer_data)
                for sig in (signal.SIGTERM,signal.SIGINT,signal.SIGHUP):
                    old = signal.signal(sig, lambda signum, frame: forward(proc,signum))
                    stack.callback(signal.signal,sig,old)
                writer.write(b"go\n")
            except BaseException:
                writer.close()
                forward(proc,signal.SIGTERM)
                proc.wait()
                raise
            finally:
                writer.close()
            out = stack.enter_context((folder/"stdout.log").open("rb",buffering=0))
            err = stack.enter_context((folder/"stderr.log").open("rb",buffering=0))
            out_target, err_target = sys.stdout.buffer, sys.stderr.buffer
            while proc.poll() is None:
                out_target = relay(out,out_target)
                err_target = relay(err,err_target)
                try:
                    proc.wait(timeout=.15)
                except subprocess.TimeoutExpired:
                    pass
            code = proc.returncode if proc.returncode >= 0 else 128-proc.returncode
            try:
                sealed = seal_identity(state,channel,version,candidate)
            except (ValueError, OSError):
                sealed = None
            if code == 0 and not sealed:
                stderr.write(b"Prepare exited without a matching seal.\n")
                code = 1
            for stream in (stdout,stderr):
                os.fsync(stream.fileno())
            record.update(outcome=("interrupted" if proc.returncode<0 else "failed") if code else "prepared",
                          exitCode=code,workerReturnCode=proc.returncode,finishedAt=time.time(),
                          seal=sealed if code == 0 else None, observedSeal=sealed if code else None,
                          lastPhase=(load(folder/"phase.json") or {}).get("phase"),
                          reusedSeal=bool(not code and before), stdoutSha256=digest(folder/"stdout.log"),
                          stderrSha256=digest(folder/"stderr.log"))
            atomic_json(folder/"run.json",record)
            relay(out,out_target)
            relay(err,err_target)
            return code


def forward(proc, signum):
    if proc.poll() is None:
        try:
            os.killpg(proc.pid,signum)
        except ProcessLookupError:
            pass


if __name__ == "__main__":
    try:
        if len(sys.argv) < 2:
            raise ValueError("Use dev/release/release.sh")
        if sys.argv[1] == "status":
            state, channel, version, candidate = sys.argv[2:]
            record = latest(Path(state).resolve(),channel,version,candidate)
            if not record:
                raise ValueError("No prepare run for this candidate")
            print(json.dumps(record,indent=2,ensure_ascii=False))
        else:
            sys.exit(supervise(Path(sys.argv[1]),Path(sys.argv[2]),sys.argv[3:]))
    except (OSError, ValueError) as error:
        sys.exit(f"Release failed: {error}")

