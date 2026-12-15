"""Run Windows acceptance checks independently and resume only what is missing.

Each check is a separate PowerShell process with its own scratch directory.  The
contract script writes ``checks/<id>.json``; this module validates that receipt
against the package identity and the current script bytes before copying it into
a content-addressed store.  A check whose receipt still matches is never run
again.
"""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import nullcontext
import fnmatch
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import threading
from dataclasses import dataclass
from datetime import datetime, timezone
from zipfile import ZipFile

from release_protocol import sha256_bytes
from requirements import windows_environment
from verify_windows_receipts import REQUIRED, load_check_definitions
import stages

FAILED_LINES = 40
DETAIL_LINES = 3
DEFAULT_TIMEOUT = 3600
TIMEOUT_ENV = "REDUCTION_WINDOWS_CHECK_TIMEOUT"
STATE_ENV = "REDUCTION_WINDOWS_CHECKS_STATE"
# Each contract process takes Local\ReductionWindowsAcceptance-<SID> before it unpacks or
# installs anything. The pool overlaps process startup and independent work, but that
# named mutex still serializes the Windows-profile work; do not raise the bound without
# rechecking which pairs can collide.
WINDOWS_CHECK_WORKERS = 3
FAILURE_EVIDENCE_SUFFIX = ".failed-evidence"
FAILURE_REPORT_SUFFIXES = (".json", ".log", ".txt", ".xml", ".html", ".csv", ".out")
FAILURE_REPORT_MAX_FILE_BYTES = 256 * 1024
FAILURE_REPORT_MAX_TOTAL_BYTES = 1024 * 1024
FAILURE_REPORT_MAX_FILES = 64
_FAILURE_SKIP_DIRS = {"tmp"}
_FAILURE_SKIP_PREFIXES = ("candidate-", "rd-pkg-")

_CHECKDIR = "dev/checks/platform/windows"


@dataclass(frozen=True)
class Check:
    """One runnable process that writes the receipt named by ``id``."""

    id: str
    suite: str
    scripts: tuple[str, ...]
    exclusive: bool = True
    early: bool = False
    products: tuple[str, ...] = ()
    package_inputs: tuple[str, ...] = ()


def windows_checks_file():
    """The Windows acceptance list named by the one release stage manifest."""
    data = stages.load()
    rows = [row for row in stages.stage_rows(data) if "windows" in row["entries"]]
    if len(rows) != 1:
        raise ValueError("The stage manifest must name exactly one windows executor")
    checks_file = rows[0].get("checksFile")
    if not isinstance(checks_file, str):
        raise ValueError("The windows stage does not name its checksFile")
    return stages.ROOT / checks_file


CHECKS = tuple(Check(definition["id"], definition["suite"], tuple(definition["scripts"]),
                     exclusive=definition.get("exclusive", True),
                     early=definition.get("early", False),
                     products=tuple(definition.get("products", ())),
                     package_inputs=tuple(definition.get("packageInputs", ())))
               for definition in load_check_definitions(windows_checks_file()))

ALL_IDS = {check.id for check in CHECKS}


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def _script_files(source, scripts):
    """Resolve literal paths and glob patterns, keeping each file once."""
    files = {}
    for entry in scripts:
        matches = sorted(Path(source).glob(entry))
        if not matches:
            matches = [Path(source) / entry]
        for path in matches:
            files.setdefault(str(path), path)
    return list(files.values())


def scripts_sha256(source, scripts):
    """Hash the bytes of every executed script, sorted by name."""
    digest = hashlib.sha256()
    for path in sorted(_script_files(source, scripts), key=lambda item: item.name):
        digest.update(path.read_bytes())
    return digest.hexdigest()


def _input_files(source, patterns):
    """Resolve product-file globs in the source tree, sorted by relative path."""
    files = {}
    root = Path(source)
    for entry in patterns:
        matches = sorted(root.glob(entry))
        if not matches and not any(char in entry for char in "*?["):
            matches = [root / entry]
        for path in matches:
            if path.is_file() and not path.is_symlink():
                files.setdefault(path.relative_to(root).as_posix(), path)
    return [files[name] for name in sorted(files)]


def check_inputs_sha256(package, source, check, scripts_digest=None):
    """Hash what this check actually reads: scripts, product files and used package members."""
    digest = hashlib.sha256()
    scripts_digest = scripts_digest or scripts_sha256(source, check.scripts)
    digest.update(b"scripts\0" + scripts_digest.encode() + b"\0")
    for path in _input_files(source, check.products):
        digest.update(b"product\0" + path.relative_to(Path(source)).as_posix().encode() + b"\0")
        digest.update(path.read_bytes())
    if check.package_inputs:
        with ZipFile(package) as archive:
            names = archive.namelist()
            selected = sorted({name for pattern in check.package_inputs for name in names
                               if not name.endswith('/') and fnmatch.fnmatchcase(name, pattern)})
            for name in selected:
                digest.update(b"package\0" + name.encode() + b"\0")
                with archive.open(name) as stream:
                    for block in iter(lambda: stream.read(1024 * 1024), b""):
                        digest.update(block)
    return digest.hexdigest()


def package_identity(package):
    package = Path(package)
    with ZipFile(package) as archive:
        raw = archive.read("bundle/release-manifest.json")
    manifest = json.loads(raw)
    try:
        release_id, source_version = manifest["releaseId"], manifest["sourceVersion"]
    except (KeyError, TypeError):
        raise ValueError("Windows package manifest lacks release identity")
    return {"packageSha256": sha256_file(package), "manifestSha256": sha256_bytes(raw),
            "releaseId": release_id, "sourceVersion": source_version}


def _state_root(state):
    return Path(state or os.environ.get(STATE_ENV) or Path.home() / ".local/state/reduction")


def store_dir(state, package_sha):
    return _state_root(state) / "windows-checks" / package_sha


def inputs_dir(state, inputs_digest):
    return _state_root(state) / "windows-checks" / "inputs" / inputs_digest


def _atomic_write(path, payload):
    path = Path(path)
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    fd, name = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(payload)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(name, 0o600)
        os.replace(name, path)
    finally:
        Path(name).unlink(missing_ok=True)


def _read_json(path):
    try:
        return json.loads(Path(path).read_text(encoding="utf-8-sig"))
    except (OSError, ValueError):
        return None


def _receipt_valid(receipt, identity, scripts_digest, receipt_id, inputs_digest=None):
    return (isinstance(receipt, dict) and receipt.get("schema") == 1
            and receipt.get("check") == receipt_id
            and receipt.get("packageSha256") == identity["packageSha256"]
            and receipt.get("manifestSha256") == identity["manifestSha256"]
            and receipt.get("releaseId") == identity["releaseId"]
            and receipt.get("sourceVersion") == identity["sourceVersion"]
            and receipt.get("scriptsSha256") == scripts_digest
            and (inputs_digest is None or receipt.get("checkInputsSha256") == inputs_digest))


def _cache_valid(receipt, check, scripts_digest, inputs_digest):
    return (isinstance(receipt, dict) and receipt.get("schema") == 1
            and receipt.get("check") == check.id
            and receipt.get("scriptsSha256") == scripts_digest
            and receipt.get("checkInputsSha256") == inputs_digest)


def valid_receipt(state, identity, check, scripts_digest, inputs_digest=None):
    store = store_dir(state, identity["packageSha256"])
    receipt = _read_json(store / (check.id + ".json"))
    if not _receipt_valid(receipt, identity, scripts_digest, check.id, inputs_digest):
        return None
    return receipt


def valid_cached(state, check, scripts_digest, inputs_digest):
    receipt = _read_json(inputs_dir(state, inputs_digest) / (check.id + ".json"))
    if not _cache_valid(receipt, check, scripts_digest, inputs_digest):
        return None
    return receipt


def _check_state(package, source, state):
    identity = package_identity(package)
    scripts, inputs, needed = {}, {}, []
    for check in CHECKS:
        scripts[check.id] = scripts_sha256(source, check.scripts)
        inputs[check.id] = check_inputs_sha256(package, source, check, scripts[check.id])
        if (valid_receipt(state, identity, check, scripts[check.id], inputs[check.id]) is None
                and valid_cached(state, check, scripts[check.id], inputs[check.id]) is None):
            needed.append(check)
    return identity, scripts, inputs, needed


def plan(package, source, *, state=None):
    """Return the checks that do not have complete, matching receipts."""
    return _check_state(package, source, state)[3]


def _bind_receipt(cached, identity, check, scripts_digest, inputs_digest):
    return {"schema": 1, "check": check.id, **identity,
            "scriptsSha256": scripts_digest, "checkInputsSha256": inputs_digest,
            "completedUtc": cached.get("completedUtc") or datetime.now(timezone.utc).isoformat()}


def _materialize_cached(state, identity, check, scripts_digest, inputs_digest):
    cached = valid_cached(state, check, scripts_digest, inputs_digest)
    if cached is None:
        return False
    store = store_dir(state, identity["packageSha256"])
    store.mkdir(mode=0o700, parents=True, exist_ok=True)
    _atomic_write(store / (check.id + ".json"),
                  (json.dumps(_bind_receipt(cached, identity, check, scripts_digest, inputs_digest),
                              indent=2) + "\n").encode())
    (store / (check.id + ".failed.json")).unlink(missing_ok=True)
    shutil.rmtree(store / (check.id + FAILURE_EVIDENCE_SUFFIX), ignore_errors=True)
    return True


def _select(only):
    if not only:
        return None
    unknown = set(only) - ALL_IDS
    if unknown:
        raise ValueError("Unknown Windows check id: " + ", ".join(sorted(unknown)))
    return [check for check in CHECKS if check.id in only]


def _windows_path(path):
    text = str(path)
    if os.name == "nt" or re.match(r"^[A-Za-z]:[\\/]", text) or text.startswith("\\\\"):
        return text
    try:
        return subprocess.check_output(["wslpath", "-w", text], text=True).strip()
    except (OSError, subprocess.CalledProcessError):
        return text


def _decode(value):
    if value is None:
        return ""
    return value.decode(errors="replace") if isinstance(value, bytes) else value


def _execute(check, evidence, command, env, timeout):
    result = subprocess.run(command, env=env, timeout=timeout, capture_output=True, text=True,
                            errors="replace")
    return result.returncode, (result.stdout or "") + (result.stderr or "")


def _output_lines(output):
    return _decode(output).splitlines()[-FAILED_LINES:]


def _kept_failure_evidence(check_dir, target):
    """Copy only the check's report files beside its failure receipt.

    The unpacked package, installation fixtures and scratch directories are not
    evidence; the per-file and total limits keep an unexpectedly chatty check from
    filling the state directory.
    """
    check_dir, target = Path(check_dir), Path(target)
    shutil.rmtree(target, ignore_errors=True)
    target.mkdir(mode=0o700, parents=True, exist_ok=True)
    kept, total = [], 0
    for path in sorted(check_dir.rglob("*")):
        if len(kept) >= FAILURE_REPORT_MAX_FILES:
            break
        if path.is_symlink() or not path.is_file():
            continue
        relative = path.relative_to(check_dir)
        if relative.parts[0] in _FAILURE_SKIP_DIRS or relative.parts[0].startswith(_FAILURE_SKIP_PREFIXES):
            continue
        if path.suffix.lower() not in FAILURE_REPORT_SUFFIXES:
            continue
        size = path.stat().st_size
        if size > FAILURE_REPORT_MAX_FILE_BYTES or total + size > FAILURE_REPORT_MAX_TOTAL_BYTES:
            continue
        destination = target / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, destination)
        kept.append(relative.as_posix())
        total += size
    if not kept:
        shutil.rmtree(target, ignore_errors=True)
        return None, kept, total
    return target, kept, total


def _failure_receipt(identity, check, scripts_digest, output, evidence=None):
    receipt = {"schema": 1, "check": check.id, "packageSha256": identity["packageSha256"],
               "manifestSha256": identity["manifestSha256"], "releaseId": identity["releaseId"],
               "sourceVersion": identity["sourceVersion"], "scriptsSha256": scripts_digest,
               "completedUtc": datetime.now(timezone.utc).isoformat(), "output": _output_lines(output)}
    if evidence is not None:
        receipt["evidence"] = evidence
    return receipt


def failure_summary(package, failures, *, state=None):
    """Name each failed check with the last meaningful lines it printed."""
    identity = package_identity(package)
    store = store_dir(_state_root(state), identity["packageSha256"])
    summary = []
    for check_id in failures:
        receipt = _read_json(store / (check_id + ".failed.json")) or {}
        lines = [line.strip() for line in receipt.get("output", []) if line.strip()]
        detail = " / ".join(lines[-DETAIL_LINES:]) if lines else "no output recorded"
        summary.append(f"{check_id}: {detail}")
    return summary


def _run_one(check, *, source, staged_package, contract, powershell, java_home, timeout,
             execute, env, evidence_root, identity, timing=None):
    """Run one contract process. It only reads shared inputs and writes inside its own dir."""
    check_dir = evidence_root / check.id
    if check_dir.exists():
        shutil.rmtree(check_dir, ignore_errors=True)
    check_dir.mkdir(parents=True)
    scratch = check_dir / "tmp"
    scratch.mkdir()
    scripts_digest = scripts_sha256(source, check.scripts)
    command = [str(powershell), "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
               "-File", _windows_path(contract), "-Package", _windows_path(staged_package),
               "-EvidenceDir", _windows_path(check_dir), "-Check", check.id]
    if java_home:
        command.extend(["-JavaHome", _windows_path(java_home)])
    child_env = dict(os.environ if env is None else env)
    scratch_path = _windows_path(scratch)
    child_env.update(windows_environment(child_env, TEMP=scratch_path, TMP=scratch_path))
    timed = timing.phase("windows.check." + check.id, parent="windows-checks") if timing else nullcontext()
    with timed:
        try:
            code, output = execute(check, check_dir, command, child_env, timeout)
        except subprocess.TimeoutExpired as error:
            code, output = -1, _decode(error.output) + "\nTimed out after %s seconds" % timeout
    receipt = None
    if code == 0:
        receipt = _read_json(check_dir / "checks" / (check.id + ".json"))
        if not _receipt_valid(receipt, identity, scripts_digest, check.id):
            code = 1
            output += "\nThe check did not write a matching receipt"
    return check, check_dir, code, output, scripts_digest


def run(package, source, *, state=None, evidence=None, only=None, failed=False,
        powershell=None, java_home=None, timeout=None, execute=None, env=None, keep_evidence=False,
        workers=None, report=None, timing=None):
    """Run every selected check; return the ids that failed, never stopping early."""
    package = Path(package)
    source = Path(source)
    state = _state_root(state)
    identity, scripts, inputs, needed = _check_state(package, source, state)
    store = store_dir(state, identity["packageSha256"])
    store.mkdir(mode=0o700, parents=True, exist_ok=True)
    # Where the checks work and where the caller wants the results kept are different places.
    # The checks unpack the ZIP and install fixtures with .NET and Windows tools, which reject
    # \\wsl.localhost paths, so the working directory is always on a Windows drive when one is
    # configured; a caller's evidence directory only receives the kept files afterwards.
    windows_temp = os.environ.get("REDUCTION_WINDOWS_TEMP", "").strip()
    if windows_temp:
        if not Path(windows_temp).is_dir():
            raise ValueError("REDUCTION_WINDOWS_TEMP is not a directory: " + windows_temp)
        evidence_root = Path(tempfile.mkdtemp(prefix="rdc-", dir=windows_temp))
        owns_root = True
    elif evidence is None:
        evidence_root = Path(tempfile.mkdtemp(prefix="rdc-", dir=store))
        owns_root = True
    else:
        evidence_root = Path(evidence)
        owns_root = False
    evidence_root.mkdir(parents=True, exist_ok=True)
    selected = list(_select(only) if only else needed)
    selected_ids = {check.id for check in selected}
    for check in CHECKS:
        if check.id not in selected_ids:
            _materialize_cached(state, identity, check, scripts[check.id], inputs[check.id])
    if report is not None:
        report([check.id for check in CHECKS if check.id not in selected_ids],
               [check.id for check in selected])
    # .NET's ZIP reader rejects UNC paths into WSL, so a package kept in the Linux state
    # directory is handed to the checks as a verified copy on the Windows drive.
    staged_package = package
    if owns_root and os.name != "nt" and _windows_path(package).startswith("\\\\"):
        staged_package = evidence_root / package.name
        shutil.copyfile(package, staged_package)
        if sha256_file(staged_package) != identity["packageSha256"]:
            raise ValueError("Staged Windows package differs from the candidate")
    powershell = powershell or os.environ.get("REDUCTION_WINDOWS_POWERSHELL") or "powershell.exe"
    timeout = timeout or int(os.environ.get(TIMEOUT_ENV, DEFAULT_TIMEOUT))
    execute = execute or _execute
    contract = source / _CHECKDIR / "windows-contracts.ps1"
    out_of_order = {}
    exclusive_error = []

    def execute_one(check):
        result = _run_one(check, source=source, staged_package=staged_package,
                          contract=contract, powershell=powershell, java_home=java_home,
                          timeout=timeout, execute=execute, env=env,
                          evidence_root=evidence_root, identity=identity, timing=timing)
        out_of_order[check.id] = result

    parallel = [check for check in selected if not check.exclusive]
    exclusive = [check for check in selected if check.exclusive]

    def run_exclusive():
        try:
            for check in exclusive:
                execute_one(check)
        except BaseException as error:
            exclusive_error.append(error)

    if selected:
        worker = threading.Thread(target=run_exclusive, name="windows-exclusive-checks")
        if exclusive:
            worker.start()
        bound = max(1, min(int(workers or WINDOWS_CHECK_WORKERS), len(parallel))) if parallel else 1
        if parallel:
            with ThreadPoolExecutor(max_workers=bound) as pool:
                futures = [pool.submit(execute_one, check) for check in parallel]
                for future in futures:
                    future.result()
        if exclusive:
            worker.join()
            if exclusive_error:
                raise exclusive_error[0]
    # Collect in CHECKS order, so receipts and failures do not depend on finish order.
    results = [out_of_order[check.id] for check in selected]
    failures = []
    for check, check_dir, code, output, scripts_digest in results:
        if code == 0:
            raw = _read_json(check_dir / "checks" / (check.id + ".json"))
            record = _bind_receipt(raw, identity, check, scripts_digest, inputs[check.id])
            payload = (json.dumps(record, indent=2) + "\n").encode()
            _atomic_write(inputs_dir(state, inputs[check.id]) / (check.id + ".json"), payload)
            _atomic_write(store / (check.id + ".json"), payload)
            (store / (check.id + ".failed.json")).unlink(missing_ok=True)
            shutil.rmtree(store / (check.id + FAILURE_EVIDENCE_SUFFIX), ignore_errors=True)
        else:
            evidence_path, kept, kept_bytes = _kept_failure_evidence(
                check_dir, store / (check.id + FAILURE_EVIDENCE_SUFFIX))
            failure_evidence = None
            if evidence_path is not None:
                failure_evidence = {"path": str(evidence_path), "files": kept, "bytes": kept_bytes}
                output = output.rstrip("\n") + "\nFailure evidence: " + str(evidence_path) + "\n"
                print("Evidence for " + check.id + ": " + str(evidence_path))
            _atomic_write(store / (check.id + ".failed.json"),
                          (json.dumps(_failure_receipt(identity, check, scripts_digest, output,
                                                       evidence=failure_evidence),
                                      indent=2) + "\n").encode())
            failures.append(check.id)
        if not keep_evidence:
            shutil.rmtree(check_dir, ignore_errors=True)
    if owns_root and not keep_evidence:
        shutil.rmtree(evidence_root, ignore_errors=True)
    return failures


def suite_receipts(package, source, *, state=None, evidence=None):
    """Synthesise the two suite receipts accepted by verify_windows_receipts.verify."""
    state = _state_root(state)
    identity = package_identity(package)
    valid = {}
    missing = []
    for check in CHECKS:
        scripts_digest = scripts_sha256(source, check.scripts)
        inputs_digest = check_inputs_sha256(package, source, check, scripts_digest)
        receipt = _read_json(store_dir(state, identity["packageSha256"]) / (check.id + ".json"))
        if _receipt_valid(receipt, identity, scripts_digest, check.id, inputs_digest):
            valid[check.id] = receipt
        else:
            missing.append(check.id)
    if missing:
        raise ValueError("Missing Windows check receipts: " + ", ".join(sorted(set(missing))))
    receipts = []
    for suite in ("Package", "Interactive"):
        required = REQUIRED[suite]
        if not required.issubset(valid):
            raise ValueError("Incomplete Windows contract evidence for " + suite)
        receipts.append({"schema": 1, "suite": suite, "checks": sorted(required),
                         "packageSha256": identity["packageSha256"],
                         "releaseId": identity["releaseId"],
                         "manifestSha256": identity["manifestSha256"],
                         "sourceVersion": identity["sourceVersion"],
                         "completedUtc": datetime.now(timezone.utc).isoformat()})
    if evidence is not None:
        evidence = Path(evidence)
        evidence.mkdir(parents=True, exist_ok=True)
        for receipt in receipts:
            _atomic_write(evidence / (receipt["suite"].lower() + ".json"),
                          (json.dumps(receipt, indent=2) + "\n").encode())
    return receipts


def status(package, source, *, state=None, only=None):
    needed = plan(package, source, state=state)
    if only:
        selected = {check.id for check in _select(only)}
        needed = [check for check in needed if check.id in selected]
    return needed


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("action", choices=("status", "run"))
    parser.add_argument("--package", required=True, type=Path)
    parser.add_argument("--source", required=True, type=Path)
    parser.add_argument("--state", type=Path)
    parser.add_argument("--evidence", type=Path)
    parser.add_argument("--powershell")
    parser.add_argument("--java-home")
    parser.add_argument("--timeout", type=int)
    parser.add_argument("--only", action="append", default=[])
    parser.add_argument("--failed", action="store_true")
    args = parser.parse_args(argv)
    if args.action == "status":
        needed = status(args.package, args.source, state=args.state, only=args.only)
        labels = " ".join(check.id for check in needed)
        print("needed: " + labels if labels else "needed: none")
        return 0
    failures = run(args.package, args.source, state=args.state, evidence=args.evidence,
                   only=args.only, failed=args.failed, powershell=args.powershell,
                   java_home=args.java_home, timeout=args.timeout)
    if failures:
        print("FAILED " + " ".join(failures))
        return 1
    print("PASS")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
