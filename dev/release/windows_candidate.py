"""Build and accept a private Windows candidate from the orchestrator's frozen source tree (WSL)."""
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import tempfile
from zipfile import ZipFile

from android_transport import require, sha
from bundle_windows_cards import verified_build
from requirements import load_requirements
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


def run_native(source, distribution, stage, version, channel):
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
    if cache:
        # WSL forwards a variable to a Windows process only when WSLENV names it; /w keeps the
        # value as written, so give PowerShell the Windows form of the directory.
        require(Path(cache).is_dir(), "REDUCTION_WINDOWS_SHELL_CACHE is not a directory: " + cache)
        env["REDUCTION_WINDOWS_SHELL_CACHE"] = native(cache) if cache.startswith("/") else cache
        names = [name for name in env.get("WSLENV", "").split(":") if name]
        if not any(name.split("/")[0] == "REDUCTION_WINDOWS_SHELL_CACHE" for name in names):
            names.append("REDUCTION_WINDOWS_SHELL_CACHE/w")
        env["WSLENV"] = ":".join(names)
    if os.environ.get("REDUCTION_WINDOWS_CHECKS", "").strip().lower() == "monolithic":
        subprocess.run(command, cwd=source, check=True, env=env)
        return
    subprocess.run(command + ["-BuildOnly"], cwd=source, check=True, env=env)
    package = stage / f"Reduction-Windows-x64-v{version}.zip"
    build = json.loads((stage / "windows-build.json").read_text(encoding="utf-8-sig"))
    java_home = os.environ.get("REDUCTION_WINDOWS_JAVA_HOME") or build.get("javaHome")
    from windows_checks import run as run_checks, suite_receipts
    timeout = int(os.environ.get("REDUCTION_WINDOWS_CHECK_TIMEOUT", "3600"))
    failures = run_checks(package, source, evidence=stage / "checks",
                          powershell=ps, java_home=java_home, timeout=timeout)
    if failures:
        raise RuntimeError("Windows checks failed: " + ", ".join(failures))
    suite_receipts(package, source, evidence=stage)


def build_windows(source: Path, distribution: Path, output: Path, version: str, channel: str, *,
                  source_version: str | None = None, commit: str | None = None) -> Path:
    """Return a ZIP accepted by the package and interactive Windows contracts. Never publishes."""
    from android_publish import locked, save

    require(channel in ("internal", "beta", "stable", "trial") and re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version),
            "Invalid Windows version or release channel")
    source = source.resolve(strict=True)
    if commit is None and (source / ".git").exists():
        commit = subprocess.check_output(["git", "rev-parse", "--verify", "HEAD^{commit}"], cwd=source, text=True).strip()
    distribution = distribution.resolve(strict=True)
    output.mkdir(mode=0o700, parents=True, exist_ok=True)
    output = output.resolve()
    package = output / f"Reduction-Windows-x64-v{version}.zip"
    receipt = output / "windows-receipt.json"
    with locked(output / ".windows.lock"):
        if ((source / "dev/release/package_inputs.py").is_file()
                and (source / "dev/release/windows-runtime-requirements.txt").is_file()):
            from package_inputs import check_package_inputs
            failures = check_package_inputs(source, distribution)
            require(not failures, "Windows package inputs are inconsistent: " + "; ".join(failures))
        fingerprint, entries = source_identity(source, distribution, source_version, commit)
        classpath = {file.name: sha(file) for file in (distribution / "lib").iterdir()}
        with tempfile.TemporaryDirectory(prefix=".windows-", dir=output) as folder:
            stage = Path(folder)
            if package.exists():
                require(receipt.is_file(), "An unverified same-name Windows package already exists")
                record = json.loads(receipt.read_bytes())
                suites = record["suites"]
            else:
                run_native(source, distribution, stage, version, channel)
                suites = [json.loads((stage / (suite + ".json")).read_text(encoding="utf-8-sig"))
                          for suite in ("package", "interactive")]
            candidate = package if package.exists() else stage / package.name
            evidence = verify(suites)
            identity = inspect_package(candidate, version, channel, fingerprint, entries, classpath)
            require(all(evidence.get(key) == value for key, value in identity.items()),
                    "Windows contract suites did not verify these final ZIP bytes")
            result = dict(schema=1, platform="windows-x64", channel=channel, versionName=version, commit=commit,
                          zip=package.name, size=candidate.stat().st_size, desktopJarSha256=classpath["desktop.jar"],
                          checks=evidence["checks"], suites=suites, **identity)
            if candidate == package:
                require(record == result, "Existing Windows candidate receipt differs from the frozen build")
            else:
                save(receipt, result)
                os.link(candidate, package)
    return package
