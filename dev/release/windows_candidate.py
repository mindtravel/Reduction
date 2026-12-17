"""Build and accept a private Windows candidate from the orchestrator's frozen source tree (WSL)."""
from contextlib import nullcontext
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import tempfile
from zipfile import BadZipFile, ZipFile

from android_transport import require, sha
from bundle_windows_cards import normalize_windows_libraries, verified_build
from requirements import load_requirements, windows_environment
from source_layout import source_path, recorded_layout
from source_archive import selected as selected_source
from verify_windows_receipts import verify


def native(path):
    return subprocess.check_output(["wslpath", "-w", str(path)], text=True).strip()


def source_identity(source, distribution, expected, commit):
    jar = distribution / "lib/desktop.jar"
    with ZipFile(jar) as archive:
        fingerprint, entries = verified_build(archive, distribution / "lib", source)
    require(entries and (expected is None or expected == fingerprint), "Desktop distribution has a different source fingerprint")
    for name, digest in entries.items():
        parts = PurePosixPath(name)
        require(not parts.is_absolute() and ".." not in parts.parts and "\\" not in name and ":" not in name
                and str(parts) == name, "Invalid path in desktop source manifest")
        path = (source / name).resolve(strict=True)
        require(path.is_relative_to(source) and sha(path) == digest, f"Frozen Windows build input differs: {name}")
    if commit:
        require(re.fullmatch(r"[a-f0-9]{40}|[a-f0-9]{64}", commit), "Expected a full Git commit ID")
        repo = source if (source / ".git").exists() else Path(__file__).resolve().parents[2]
        objects = subprocess.check_output(["git", "ls-tree", "-r", "-z", "--full-tree", commit], cwd=repo)
        # The source archive can also include trace-verified model inputs fetched by Gradle's prerequisites.
        # Build and verification scripts in the commit are checked even when absent from the JAR trace.
        names = set()
        for row in objects.split(b"\0"):
            if not row:
                continue
            header, raw_name = row.split(b"\t", 1)
            mode, kind, oid = header.split()
            name = raw_name.decode()
            verification_source = name.startswith(("dev/release/", "dev/checks/",
                                                   "tools/release/", "tools/desktop-check/"))
            if name not in entries and (not verification_source or
                    name.startswith("dev/checks/") and not selected_source(name)):
                continue
            require(kind == b"blob" and mode in (b"100644", b"100755"), f"Unexpected Git input: {name}")
            data = (source / name).read_bytes()
            blob = hashlib.new("sha1" if len(oid) == 40 else "sha256", b"blob " + str(len(data)).encode() + b"\0" + data)
            require(blob.hexdigest().encode() == oid, f"Frozen Windows source differs from Git commit: {name}")
            names.add(name)
        generated = tuple(f"{android}/src/main/assets/{kind}/"
                          for android in ("device/android", "app") for kind in ("kws", "kws-en", "vad")) + tuple(
                              f"platform/android/resources/assets/{kind}/" for kind in ("kws", "kws-en", "vad"))
        generated_models = {f"{android}/libs/sherpa-onnx-arm64.aar" for android in ("platform/android", "device/android", "app")}
        missing = {name for name in entries if name not in names and not name.startswith(generated)
                   and name not in generated_models}
        runner = source_path(source, "dev/release/run-windows-candidate.ps1", "tools/release/run-windows-candidate.ps1")
        require(not missing and runner.relative_to(source).as_posix() in names,
                "Git commit does not contain the frozen Windows source and checker")
    return fingerprint, entries


def inspect_package(package, version, channel, fingerprint, entries, classpath):
    with ZipFile(package) as archive:
        raw = archive.read("bundle/release-manifest.json")
        manifest = json.loads(raw)
        require(manifest.get("schema") == 2 and manifest.get("channel") == channel
                and manifest.get("sourceVersion") == fingerprint
                and re.fullmatch(re.escape(version) + r"-[a-f0-9]{32}", manifest["releaseId"]),
                "Windows ZIP identity differs from the requested source, channel or version")
        packaged = {name[4:]: value for name, value in manifest["files"].items() if name.startswith("lib/")}
        require(packaged == classpath, "Windows package classpath differs from the frozen distribution")
        expected = entries.get(recorded_layout(entries).windows + "/install-package.ps1")
        require(hashlib.sha256(archive.read("install-package.ps1")).hexdigest() == expected,
                "Windows ZIP's external installer differs from the frozen source")
    return dict(sourceVersion=fingerprint, manifestSha256=hashlib.sha256(raw).hexdigest(),
                releaseId=manifest["releaseId"], packageSha256=sha(package))


class WindowsCheckFailure(ValueError):
    """The built package exists but one or more of its Windows checks failed."""


def windows_package_name(version):
    return f"Reduction-Windows-x64-v{version}.zip"


def kept_dir(keep, source_version, version, channel):
    """Name a retained package by the identity a later prepare can look up."""
    return Path(keep) / f"{channel}-{version}-{source_version}"


def _discard_kept(keep, source_version, version, channel):
    if keep is None:
        return
    folder = kept_dir(keep, source_version, version, channel)
    if folder.is_dir() and not folder.is_symlink():
        shutil.rmtree(folder, ignore_errors=True)


def _keep_failed(package, keep, source_version, version, channel, build):
    """Copy a package whose checks failed into the channel's release state."""
    keep = Path(keep)
    keep.mkdir(mode=0o700, parents=True, exist_ok=True)
    destination = kept_dir(keep, source_version, version, channel)
    staging = Path(tempfile.mkdtemp(prefix=".keep-", dir=keep))
    try:
        shutil.copyfile(package, staging / package.name)
        metadata = build if isinstance(build, dict) else {}
        (staging / "windows-build.json").write_text(json.dumps(metadata, indent=2) + "\n",
                                                    encoding="utf-8")
        if destination.is_dir() and not destination.is_symlink():
            shutil.rmtree(destination)
        elif destination.exists() or destination.is_symlink():
            destination.unlink()
        staging.rename(destination)
    finally:
        if staging.exists():
            shutil.rmtree(staging, ignore_errors=True)


def _resume_package(keep, version, channel, fingerprint, entries, classpath):
    """Return the retained package only when it still has the requested identity."""
    if keep is None:
        return None
    folder = kept_dir(keep, fingerprint, version, channel)
    package = folder / windows_package_name(version)
    try:
        build = json.loads((folder / "windows-build.json").read_text(encoding="utf-8-sig"))
        require(isinstance(build, dict), "Retained Windows build metadata is invalid")
        inspect_package(package, version, channel, fingerprint, entries, classpath)
    except (OSError, ValueError, KeyError, TypeError, BadZipFile):
        _discard_kept(keep, fingerprint, version, channel)
        return None
    return package, build


def run_native(source, distribution, stage, version, channel, *, package=None, build=None, execute=None,
               timing=None, checks=True):
    requirements = load_requirements(Path(__file__).resolve().parents[2])
    ps = Path(os.environ.get("REDUCTION_WINDOWS_POWERSHELL") or requirements["REDUCTION_POWERSHELL"])
    require(ps.is_file(), "Windows candidate verification requires local Windows PowerShell through WSL")
    command = [str(ps), "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File",
               native(source / "dev/release/run-windows-candidate.ps1"),
               "-Source", native(source),
               "-Distribution", native(distribution), "-OutputDir", native(stage), "-Version", version, "-Channel", channel]
    for flag, variable in (("JavaRuntime", "JAVA_RUNTIME"), ("JavaHome", "JAVA_HOME"), ("CardPython", "CARD_PYTHON"), ("CardNode", "CARD_NODE"),
                           ("WebView2Package", "WEBVIEW2_PACKAGE"), ("WorkDir", "WORK_DIR")):
        value = os.environ.get("REDUCTION_WINDOWS_" + variable)
        if value:
            command.extend(["-" + flag, native(value) if value.startswith("/") else value])
    env = dict(os.environ)
    cache = env.get("REDUCTION_WINDOWS_SHELL_CACHE", "").strip()
    forwarded = {}
    if cache:
        require(Path(cache).is_dir(), "REDUCTION_WINDOWS_SHELL_CACHE is not a directory: " + cache)
        forwarded["REDUCTION_WINDOWS_SHELL_CACHE"] = native(cache) if cache.startswith("/") else cache
    env.update(windows_environment(env, **forwarded))
    if os.environ.get("REDUCTION_WINDOWS_CHECKS", "").strip().lower() == "monolithic":
        with (timing.phase("windows.monolithic", parent="windows-package") if timing else nullcontext()):
            subprocess.run(command, cwd=source, check=True, env=env)
        return
    if package is None:
        with (timing.phase("windows.build", parent="windows-package") if timing else nullcontext()):
            subprocess.run(command + ["-BuildOnly"], cwd=source, check=True, env=env)
        package = stage / windows_package_name(version)
        build = json.loads((stage / "windows-build.json").read_text(encoding="utf-8-sig"))
    if not checks:
        return
    java_home = os.environ.get("REDUCTION_WINDOWS_JAVA_HOME") or (build or {}).get("javaHome")
    from windows_checks import failure_summary, run as run_checks, suite_receipts
    timeout = int(os.environ.get("REDUCTION_WINDOWS_CHECK_TIMEOUT", "3600"))
    observed = {}

    def report(reused_ids, ran_ids):
        observed["reused"], observed["ran"] = reused_ids, ran_ids
        print("windows checks: reused " + (", ".join(reused_ids) or "none")
              + "; ran " + (", ".join(ran_ids) or "none"), flush=True)

    with (timing.phase("windows.checks", parent="windows-package") if timing else nullcontext()):
        failures = run_checks(package, source, evidence=stage / "checks",
                              powershell=ps, java_home=java_home, timeout=timeout,
                              execute=execute, report=report, timing=timing)
    if failures:
        details = failure_summary(package, failures)
        raise WindowsCheckFailure(
            "Windows checks failed; reused " + (", ".join(observed.get("reused", [])) or "none")
            + "; ran " + (", ".join(observed.get("ran", failures)) or "none")
            + ". " + "; ".join(details))
    suite_receipts(package, source, evidence=stage)


def check_built_package(package, source, *, state=None, evidence=None, powershell=None, java_home=None,
                        timeout=None, execute=None, report=None, timing=None):
    """Run the Windows acceptance checks against an already built package; return failures and details."""
    from windows_checks import failure_summary, run as run_checks, suite_receipts
    if powershell is None:
        requirements = load_requirements(Path(__file__).resolve().parents[2])
        powershell = Path(os.environ.get("REDUCTION_WINDOWS_POWERSHELL") or requirements["REDUCTION_POWERSHELL"])
        require(Path(powershell).is_file(),
                "Windows candidate verification requires local Windows PowerShell through WSL")
    if java_home is None:
        java_home = os.environ.get("REDUCTION_WINDOWS_JAVA_HOME")
    timeout = timeout or int(os.environ.get("REDUCTION_WINDOWS_CHECK_TIMEOUT", "3600"))

    def notify(reused_ids, ran_ids):
        print("windows checks: reused " + (", ".join(reused_ids) or "none")
              + "; ran " + (", ".join(ran_ids) or "none"), flush=True)
        if report is not None:
            report(reused_ids, ran_ids)

    failures = run_checks(Path(package), Path(source), state=state, evidence=evidence,
                          powershell=powershell, java_home=java_home, timeout=timeout,
                          execute=execute, report=notify, timing=timing)
    if failures:
        return failures, failure_summary(package, failures, state=state)
    suite_receipts(package, source, state=state, evidence=evidence)
    return [], []


def build_windows(source: Path, distribution: Path, output: Path, version: str, channel: str, *,
                  source_version: str | None = None, commit: str | None = None,
                  keep: Path | None = None, execute=None, timing=None, checks: bool = True) -> Path:
    """Return a ZIP accepted by the package and interactive Windows contracts. Never publishes."""
    from android_publish import locked, save

    require(channel in ("internal", "beta", "stable") and re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version),
            "Invalid Windows version or release channel")
    source = source.resolve(strict=True)
    if commit is None and (source / ".git").exists():
        commit = subprocess.check_output(["git", "rev-parse", "--verify", "HEAD^{commit}"], cwd=source, text=True).strip()
    distribution = distribution.resolve(strict=True)
    output.mkdir(mode=0o700, parents=True, exist_ok=True)
    output = output.resolve()
    package = output / windows_package_name(version)
    receipt = output / "windows-receipt.json"
    with locked(output / ".windows.lock"):
        if ((source / "dev/release/package_inputs.py").is_file()
                and (source / "dev/release/windows-runtime-requirements.txt").is_file()):
            from package_inputs import check_package_inputs
            failures = check_package_inputs(source, distribution)
            require(not failures, "Windows package inputs are inconsistent: " + "; ".join(failures))
        fingerprint, entries = source_identity(source, distribution, source_version, commit)
        normalize_windows_libraries(distribution / "lib")
        classpath = {file.name: sha(file) for file in (distribution / "lib").iterdir()}
        monolithic = os.environ.get("REDUCTION_WINDOWS_CHECKS", "").strip().lower() == "monolithic"
        retained = None if monolithic else _resume_package(
            keep, version, channel, fingerprint, entries, classpath)
        with tempfile.TemporaryDirectory(prefix=".windows-", dir=output) as folder:
            stage = Path(folder)
            if package.exists():
                require(receipt.is_file(), "An unverified same-name Windows package already exists")
                record = json.loads(receipt.read_bytes())
                suites = record["suites"]
                candidate = package
            elif retained is not None:
                candidate, metadata = retained
                run_native(source, distribution, stage, version, channel,
                           package=candidate, build=metadata, checks=checks,
                           **({"execute": execute} if execute is not None else {}),
                           **({"timing": timing} if timing is not None else {}))
                suites = [] if not checks else [
                    json.loads((stage / (suite + ".json")).read_text(encoding="utf-8-sig"))
                    for suite in ("package", "interactive")]
            else:
                try:
                    run_native(source, distribution, stage, version, channel, checks=checks,
                               **({"execute": execute} if execute is not None else {}),
                               **({"timing": timing} if timing is not None else {}))
                except WindowsCheckFailure:
                    built = stage / windows_package_name(version)
                    metadata = stage / "windows-build.json"
                    if keep is not None and built.is_file():
                        _keep_failed(built, keep, fingerprint, version, channel,
                                     json.loads(metadata.read_text(encoding="utf-8-sig"))
                                     if metadata.is_file() else {})
                    raise
                suites = [] if not checks else [
                    json.loads((stage / (suite + ".json")).read_text(encoding="utf-8-sig"))
                    for suite in ("package", "interactive")]
                candidate = stage / windows_package_name(version)
            evidence = verify(suites) if checks else None
            identity = inspect_package(candidate, version, channel, fingerprint, entries, classpath)
            if checks:
                require(all(evidence.get(key) == value for key, value in identity.items()),
                        "Windows contract suites did not verify these final ZIP bytes")
            result = dict(schema=1, platform="windows-x64", channel=channel, versionName=version, commit=commit,
                          zip=package.name, size=candidate.stat().st_size, desktopJarSha256=classpath["desktop.jar"],
                          checks=evidence["checks"] if checks else [], suites=suites, **identity)
            if not checks:
                result["checksOutcome"] = "not-run"
            if candidate == package:
                require(record == result, "Existing Windows candidate receipt differs from the frozen build")
            else:
                save(receipt, result)
                os.link(candidate, package)
        _discard_kept(keep, fingerprint, version, channel)
    return package
