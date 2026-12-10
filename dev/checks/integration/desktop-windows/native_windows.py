"""Prepare or run the Gradle-resolved Windows native JUnit suite. See README.md."""
import argparse
import collections
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import sys
import tempfile
import zipfile

from native_junit import discover
from native_picture import picture_status

HERE = Path(__file__).resolve().parent
RUNNER = "com.mindtravel.reduction.checks.desktopwindows.runner.WindowsNativeSuite"
MANIFEST = "reduction-source-manifest.txt"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def canonical(value):
    return (json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def sha(file):
    with file.open("rb") as stream:
        h = hashlib.sha256()
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
        return h.hexdigest()


def read(file):
    return json.loads(Path(file).read_bytes())


def child(root, name):
    path = PurePosixPath(name)
    require(name and name == path.as_posix() and not path.is_absolute() and
            all(p not in ("", ".", "..") for p in path.parts) and "\\" not in name and ":" not in name,
            f"Invalid relative path: {name!r}")
    target = root.joinpath(*path.parts)
    require(target.resolve().is_relative_to(root.resolve()), f"Path escapes {root}: {name}")
    return target


def git_identity(root, git="git"):
    args = [str(git), "--no-optional-locks", "-C", str(root)]
    marker = root / ".git"
    if os.name != "nt" and marker.is_file():
        location = marker.read_text(encoding="utf-8").strip().removeprefix("gitdir: ")
        if len(location) > 2 and location[1] == ":":
            gitdir = subprocess.check_output(["wslpath", "-u", location], text=True).strip()
            args.extend(["--git-dir", gitdir, "--work-tree", str(root)])
    head = subprocess.check_output([*args, "rev-parse", "--verify", "HEAD"], text=True).strip()
    changes = subprocess.check_output([*args, "status", "--porcelain=v1", "-z", "--untracked-files=all"])
    return {"commit": head, "dirty": bool(changes), "statusSha256": digest(changes)}


def capture(root, paths, checkpoint=None):
    files = {name: sha(child(root, name)) for name in paths}
    if checkpoint:
        from native_input import archive_identity
        git, origin = archive_identity(Path(checkpoint), root, files, sha)
    else:
        git, origin = git_identity(root), {"kind": "git-worktree"}
    return {"git": git, "origin": origin, "files": files}


def copy_checked(source, target, expected):
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, target)
    require(sha(target) == expected, f"Input changed while staging {source}")


def production_identity(jar, sources):
    with zipfile.ZipFile(jar) as archive:
        raw = archive.read(MANIFEST)
        version = archive.read("reduction-source-version.txt").decode("ascii").strip()
    require(version == digest(raw), "Distribution source manifest digest mismatch")
    for line in raw.decode("utf-8").splitlines():
        expected, name = line.split("  ", 1)
        require(sources.get(name) == expected, f"Distribution does not match the checkout: {name}")
    return version


def validate_classes(base, classpath, suite, baseline=None):
    baseline = baseline if baseline is not None else read(HERE / "native-suite.json")
    observed = {r["name"]: r for r in suite}
    require(len(observed) == len(suite) and all(r["name"] in observed and
            observed[r["name"]]["owner"] == r["owner"] and observed[r["name"]]["tests"] >= r["tests"] and
            set(r["methods"]).issubset(observed[r["name"]].get("methods", []))
            for r in baseline), "The historical 45-case baseline is incomplete")
    require(any(row["role"] == "test-fixtures" and row["component"] == ":plugin:standard:cards" for row in classpath),
            "Missing Gradle cards test-fixtures variant")
    owners = {row["name"]: row["owner"] for row in suite}
    required = {**owners, RUNNER: ":dev:checks:integration:desktop-windows",
                "org.junit.runner.JUnitCore": None, "org.hamcrest.Matcher": None}
    locations = collections.defaultdict(list)
    for artifact in classpath:
        with zipfile.ZipFile(child(base, artifact["path"])) as jar:
            entries = set(jar.namelist())
            for name in required:
                if name.replace(".", "/") + ".class" in entries:
                    locations[name].append(artifact)
    for name, owner in required.items():
        matches = locations[name]
        require(len(matches) == 1, f"Classpath must contain exactly one {name}: {matches}")
        if owner:
            require(matches[0]["component"] == owner and matches[0]["role"] == "tests",
                    f"Wrong test owner for {name}: {matches[0]}")


def stage_artifacts(graph, installed, stage, sources):
    production = {}
    windows = None
    for row in graph["distribution"]:
        artifact = Path(row["file"])
        name = artifact.name
        require(artifact.suffix == ".jar" and name not in production, f"Invalid distribution artifact: {artifact}")
        production[name] = sha(artifact)
        require(sha(installed / name) == production[name], f"installDist differs from Gradle: {name}")
        if row["component"] == ":platform:windows":
            windows = installed / name
    require({p.name for p in installed.glob("*.jar")} == set(production), "Unresolved or missing installDist JARs")
    require(windows is not None, "Distribution has no Windows platform artifact")
    classpath = []
    seen = set()
    for row in graph["classpath"]:
        file = Path(row["file"])
        name = file.name
        require(file.is_file() and file.suffix == ".jar" and name.casefold() not in seen,
                f"Classpath has a directory, missing file or colliding JAR: {file}")
        seen.add(name.casefold())
        expected = sha(file)
        if name in production:
            require(expected == production[name], f"Test and distribution dependency differ: {name}")
            file = installed / name
        relative = "classpath/" + name
        copy_checked(file, child(stage, relative), expected)
        classpath.append({"component": row["component"], "role": row["role"], "path": relative,
                          "sha256": expected, "distribution": name in production})
    require(set(production).issubset({Path(r["path"]).name for r in classpath}),
            "Native test resolution is missing a production JAR from installDist")
    return classpath, production_identity(windows, sources)


def prepare(args):
    root, graph, before, names, installed, web, suite, output, *checkpoint = args
    root, installed, web, output = (Path(p).resolve() for p in (root, installed, web, output))
    before, names, baseline = read(before), read(names), read(suite)
    require(set(names) == set(before["files"]), "Native test source membership changed during the build")
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output) as scratch:
        stage = Path(scratch) / "bundle"
        stage.mkdir()
        resolved = read(graph)
        classpath, version = stage_artifacts(resolved, installed, stage, before["files"])
        suite = discover(stage, classpath, child)
        validate_classes(stage, classpath, suite, baseline)
        baseline_only = resolved.get("baselineOnly", False)
        picture = None if baseline_only else picture_status(stage, classpath, before["files"], child)
        assets = {}
        for source in sorted(web.rglob("*")):
            if source.is_file():
                name = "web/" + source.relative_to(web).as_posix()
                assets[name] = sha(source)
                copy_checked(source, child(stage, name), assets[name])
        require("web/index.html" in assets, "Missing Gradle-generated web application")
        require(before == capture(root, names, *checkpoint), "Source revision, Git state or file contents changed during the build")
        source_bytes = canonical(before["files"])
        (stage / "sources.json").write_bytes(source_bytes)
        manifest = {"schema": 2, "git": before["git"], "origin": before["origin"], "sourceVersion": version,
                    "sourceInputsSha256": digest(source_bytes), "baseline": baseline, "suite": suite, "picture": picture,
                    "baselineOnly": baseline_only, "installationLib": str(installed),
                    "testClassDirectories": resolved.get("testClassDirectories", {}),
                    "classpath": classpath, "assets": assets}
        raw = canonical(manifest)
        identity = digest(raw)
        (stage / "manifest.json").write_bytes(raw)
        final = output / identity
        try:
            stage.rename(final)
        except OSError:
            if not final.is_dir():
                raise
            verify(final / "manifest.json")
        pointer = Path(scratch) / "latest.json"
        pointer.write_bytes(canonical({"manifest": identity + "/manifest.json", "sha256": identity}))
        os.replace(pointer, output / "latest.json")
    print(final / "manifest.json", flush=True)


def verify(manifest):
    manifest = Path(manifest).resolve(strict=True)
    if manifest.name == "latest.json":
        head = read(manifest)
        require(head["manifest"] == head["sha256"] + "/manifest.json", "Invalid native test bundle pointer")
        manifest = child(manifest.parent, head["manifest"])
    base = manifest.parent
    require(manifest.name == "manifest.json" and sha(manifest) == base.name, "Native test manifest digest mismatch")
    data = read(manifest)
    require(data["schema"] == 2 and sha(base / "sources.json") == data["sourceInputsSha256"],
            "Invalid native test source identity")
    paths = [r["path"] for r in data["classpath"]]
    require(paths and len(set(p.casefold() for p in paths)) == len(paths), "Duplicate or empty classpath")
    for row in data["classpath"]:
        require(sha(child(base, row["path"])) == row["sha256"], f"Classpath hash mismatch: {row['path']}")
    for name, expected in data["assets"].items():
        require(sha(child(base, name)) == expected, f"Web asset hash mismatch: {name}")
    require(discover(base, data["classpath"], child) == data["suite"], "Declared cases differ from actual compiled JUnit tests")
    validate_classes(base, data["classpath"], data["suite"], data["baseline"])
    if not data.get("baselineOnly"):
        require(sha(child(base, data["picture"]["path"])) == data["picture"]["sha256"] and
                sha(child(base, data["picture"]["imagePath"])) == data["picture"]["imageSha256"], "Picture evidence hash mismatch")
    return base, data


def verify_release(bundle, manifest, extract_helpers=None):
    """Check every JAR in the physical Windows ZIP or extracted release and optionally stage its helpers."""
    expected = {Path(row["path"]).name: row["sha256"] for row in manifest["classpath"] if row["distribution"]}
    helper_names = ("workspace_command.py", "workspace_stage.py", "workspace_paths.py",
                    "ReductionWorkspace.exe", "busybox.exe")
    archive = None
    try:
        if bundle.is_dir():
            names = {"lib/" + p.name for p in (bundle / "lib").glob("*.jar")}
            open_member = lambda name: child(bundle, name).open("rb")
        else:
            archive = zipfile.ZipFile(bundle)
            all_names = archive.namelist()
            require(len(all_names) == len(set(all_names)), "Duplicate Windows ZIP entries")
            headers = [n for n in all_names if PurePosixPath(n).name == "release-manifest.json"]
            require(len(headers) == 1, "Expected one Windows release manifest")
            prefix = headers[0].removesuffix("release-manifest.json")
            names = {n[len(prefix):] for n in all_names if n.startswith(prefix + "lib/") and n.endswith(".jar")}
            open_member = lambda name: archive.open(prefix + name)
        with open_member("release-manifest.json") as stream:
            raw = stream.read()
        release = json.loads(raw)
        require(release["sourceVersion"] == manifest["sourceVersion"], "Windows package source version differs")
        require(names == {"lib/" + n for n in expected}, "Windows package does not contain the tested distribution JARs")
        for name, known in expected.items():
            key = "lib/" + name
            with open_member(key) as stream:
                h = hashlib.sha256()
                for block in iter(lambda: stream.read(1024 * 1024), b""):
                    h.update(block)
            require(h.hexdigest() == known == release["files"].get(key), f"Windows package differs from tested distribution: {name}")
        if extract_helpers:
            extract_helpers.mkdir()
            for name in helper_names:
                key = "shell/" + name
                with open_member(key) as stream, (extract_helpers / name).open("wb") as out:
                    shutil.copyfileobj(stream, out)
                require(sha(extract_helpers / name) == release["files"][key], f"Packaged native helper differs: {name}")
        return {"releaseId": release["releaseId"], "manifestSha256": digest(raw),
                "zipSha256": sha(bundle) if archive is not None else None,
                "helperHashes": {n: release["files"].get("shell/" + n) for n in helper_names}}
    finally:
        if archive is not None:
            archive.close()


def retain(manifest, output, log):
    base, data = verify(manifest)
    log_data = Path(log).read_bytes()
    require(base.name.encode() in log_data and b"BUILD SUCCESSFUL" in log_data,
            "The Gradle log does not identify this successful native preparation")
    paths = ["manifest.json", "sources.json", *(r["path"] for r in data["classpath"]), *data["assets"]]
    if data["picture"] is not None:
        paths.extend([data["picture"]["path"], data["picture"]["imagePath"]])
    output = Path(output).resolve()
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
        staged = Path(tmp) / "retained.zip"
        with zipfile.ZipFile(staged, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=1) as z:
            for name in paths:
                z.write(child(base, name), base.name + "/" + name)
            z.writestr("latest.json", canonical({"manifest": base.name + "/manifest.json", "sha256": base.name}))
            z.writestr("gradle.log", log_data)
            z.writestr("build.json", canonical({"manifestSha256": base.name, "sourceVersion": data["sourceVersion"],
                                                "buildLogSha256": digest(log_data), "origin": data["origin"]}))
        verify(base / "manifest.json")
        os.replace(staged, output)
    print(json.dumps({"path": str(output), "sha256": sha(output), "manifestSha256": base.name}))


def executable(raw, label):
    path = Path(shutil.which(raw) or raw).resolve(strict=True)
    require(path.is_file(), f"Missing {label}: {path}")
    return path


def run(args):
    temp_root = Path(args.temp_root).resolve() if args.temp_root else Path(tempfile.gettempdir())
    temp_root.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="rn-", dir=temp_root) as scratch:
        run_windows(args, Path(scratch))


def run_windows(args, scratch):
    require(os.name == "nt", "Use the Windows entry point on a Windows host")
    base, manifest = verify(args.manifest)
    require(not manifest.get("baselineOnly") or args.lane == "baseline", "This candidate contains the 45-case baseline")
    checkout = Path(args.checkout).resolve(strict=True)
    sources = read(base / "sources.json")
    for name, expected in sources.items():
        require(sha(child(checkout, name)) == expected, f"Checkout changed after preparation: {name}")
    git = executable(args.git, "Git")
    if (checkout / ".git").exists():
        actual = git_identity(checkout, git)
        recorded = manifest.get("git")
        require(not recorded or actual["commit"] == recorded["commit"], "Checkout commit differs from the build")
    else:
        require(manifest["origin"]["kind"] == "internal-source-archive", "This native suite requires its Git checkout")
    bundle = Path(args.package).resolve(strict=True) if args.package else None
    helpers = scratch / "shell" if bundle and not args.supervisor else None
    release = verify_release(bundle, manifest, helpers) if bundle else None
    java = executable(args.java, "Java")
    python = executable(args.workspace_python, "workspace Python")
    supervisor = executable(args.supervisor or str(helpers / "workspace_command.py"), "workspace supervisor")
    native = [supervisor, supervisor.with_name("workspace_stage.py"), supervisor.with_name("workspace_paths.py"),
              supervisor.with_name("ReductionWorkspace.exe"), supervisor.with_name("busybox.exe")]
    for helper in native:
        if helper.suffix != ".py":
            continue
        key = "platform/windows/native/" + helper.name
        require(sha(helper) == sources[key], f"Supervisor source does not match the build: {helper.name}")
    if bundle:
        for helper in native:
            require(sha(helper) == release["helperHashes"].get(helper.name), f"Supervisor does not match the release: {helper}")
    results = Path(args.results).resolve()
    results.mkdir(parents=True, exist_ok=True)
    profile = Path(tempfile.mkdtemp(prefix="native-", dir=results))
    for name in ("config", "data", "tools", "home", "evidence", "traces"):
        (profile / name).mkdir()
    env = dict(os.environ, REDUCTION_ROOT=str(checkout), REDUCTION_WEB_ASSETS=str(base / "web"),
               REDUCTION_CONFIG_DIR=str(profile / "config"), REDUCTION_DATA_DIR=str(profile / "data"),
               REDUCTION_TOOLS_DIR=str(profile / "tools"), REDUCTION_WORKSPACE_PYTHON=str(python),
               REDUCTION_WORKSPACE_SUPERVISOR=str(supervisor), REDUCTION_GIT=str(git),
               TMP=str(scratch), TEMP=str(scratch))
    cp = os.pathsep.join(str(child(base, row["path"])) for row in manifest["classpath"])
    java_args = ["-Dfile.encoding=UTF-8", "-Djava.net.preferIPv4Stack=true", "-Duser.home=" + str(profile / "home"),
                 "-Djava.io.tmpdir=" + str(scratch), "-DdesktopSuperAgentEvidence=" + str(profile / "evidence"),
                 "-DdesktopSuperAgentTraceDirectory=" + str(profile / "traces"),
                 "-Dreduction.opencodeWorkspaceCheck=" + str(checkout / "dev/checks/plugin/harness/opencode-workspace.mjs")]
    for prop in ("superagentManagementEvidence", "superagentToolsEvidence", "superagentShellExitEvidence",
                 "conversationDeliveryEvidence", "superagentDesktopHostEvidence", "workspaceCommandsEvidence"):
        directory = profile / "evidence" / prop
        directory.mkdir()
        java_args.append("-D" + prop + "=" + str(directory))
    selected = ["offline", "picture"] if args.lane == "all" else [args.lane]
    for name in ("REDUCTION_TEST_DEEPSEEK_AUTH_FILE", "DEEPSEEK_API_KEY", "REDUCTION_PICTURE_STATUS"):
        env.pop(name, None)
    receipt = {"manifestSha256": base.name, "sourceVersion": manifest["sourceVersion"], "git": manifest["git"],
               "installationLib": manifest.get("installationLib"), "testClassDirectories": manifest.get("testClassDirectories", {}),
               "package": release, "origin": manifest["origin"], "temporaryDirectory": str(scratch),
               "externalFiles": {str(f): sha(f) for f in [java, git, python, *native]},
               "scope": args.lane, "lanes": {}, "log": "windows-native.log", "status": "started"}
    (profile / "run.json").write_bytes(canonical(receipt))
    print(profile, flush=True)
    combined = {"tests": 0, "failures": 0, "ignored": 0, "cases": []}
    try:
        for lane in selected:
            local_env = env.copy()
            if lane == "picture":
                status = child(base, manifest["picture"]["path"])
                local_env["REDUCTION_PICTURE_STATUS"] = str(status)
                if args.auth_file:
                    local_env["REDUCTION_TEST_DEEPSEEK_AUTH_FILE"] = str(Path(args.auth_file).resolve(strict=True))
                elif os.environ.get("DEEPSEEK_API_KEY"):
                    local_env["DEEPSEEK_API_KEY"] = os.environ["DEEPSEEK_API_KEY"]
                else:
                    receipt["lanes"][lane] = {"status": "blocked", "reason": "Missing authorized live-test credential"}
                    continue
            cases_file = profile / (lane + "-cases.json")
            args_file = profile / (lane + "-java.args")
            arguments = [*java_args, "-cp", cp, RUNNER, str(base / "manifest.json"), str(cases_file), lane]
            args_file.write_text("\n".join('"' + arg.replace("\\", "\\\\").replace('"', '\\"') + '"'
                                            for arg in arguments), encoding="utf-8")
            lane_log = profile / (lane + ".log")
            with lane_log.open("wb") as out:
                proc = subprocess.Popen([str(java), "@" + str(args_file)], cwd=checkout, env=local_env,
                                        stdout=out, stderr=subprocess.STDOUT)
                try:
                    code = proc.wait(timeout=args.timeout)
                except subprocess.TimeoutExpired:
                    subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"], check=False)
                    proc.wait()
                    raise
            cases = read(cases_file) if cases_file.is_file() else {}
            log = lane_log.read_bytes()
            noise = b"OverlappingFileLockException" in log
            missing_class = b"ClassNotFoundException" in log or b"NoClassDefFoundError" in log
            ok = code == 0 and cases.get("passed") is True and not noise and not missing_class
            receipt["lanes"][lane] = {"status": "passed" if ok else "failed", "exitCode": code,
                                      "cases": cases_file.name, "fileLockNoise": noise,
                                      "missingClass": missing_class, "log": lane_log.name}
            for n in ("tests", "failures", "ignored"):
                combined[n] += cases.get(n, 0)
            combined["cases"].extend(cases.get("cases", []))
        passed = all(receipt["lanes"].get(lane, {}).get("status") == "passed" for lane in selected)
        require(passed, f"Windows native scope {args.lane} did not pass; see {profile}")
        verify(base / "manifest.json")
        receipt["status"] = "passed"
    finally:
        if receipt["status"] != "passed":
            receipt["status"] = "failed"
        combined["passed"] = receipt["status"] == "passed"
        receipt["completeSuite"] = args.lane == "all" and combined["passed"]
        receipt["fileLockNoise"] = any(row.get("fileLockNoise", False) for row in receipt["lanes"].values())
        (profile / "cases.json").write_bytes(canonical(combined))
        with (profile / "windows-native.log").open("wb") as log:
            for lane in selected:
                part = profile / (lane + ".log")
                if part.exists():
                    log.write((lane + "\n").encode() + part.read_bytes() + b"\n")
        (profile / "run.json").write_bytes(canonical(receipt))


def main(argv):
    if argv[0] == "capture":
        root, paths, target, *checkpoint = map(Path, argv[1:])
        target.write_bytes(canonical(capture(root.resolve(), read(paths), *checkpoint)))
    elif argv[0] == "prepare":
        prepare(argv[1:])
    elif argv[0] == "verify":
        print(verify(argv[1])[0])
    elif argv[0] == "retain":
        parser = argparse.ArgumentParser(description="Retain a complete native suite and its successful Gradle log")
        for flag in ("--manifest", "--output", "--build-log"):
            parser.add_argument(flag, required=True)
        options = parser.parse_args(argv[1:])
        retain(options.manifest, options.output, options.build_log)
    elif argv[0] == "run":
        parser = argparse.ArgumentParser(description="Run the sealed Gradle suite on Windows")
        parser.add_argument("--manifest", required=True)
        parser.add_argument("--checkout", default=HERE.parents[3])
        parser.add_argument("--results", required=True)
        parser.add_argument("--temp-root", help="Short local root for isolated JVM and SQLite temporary paths")
        parser.add_argument("--java", default="java")
        parser.add_argument("--git", default=os.environ.get("REDUCTION_GIT") or "git")
        parser.add_argument("--workspace-python", default=os.environ.get("REDUCTION_WORKSPACE_PYTHON") or sys.executable)
        parser.add_argument("--supervisor", default=os.environ.get("REDUCTION_WORKSPACE_SUPERVISOR"))
        parser.add_argument("--package", help="The actual Windows release ZIP or a complete extracted release bundle")
        parser.add_argument("--lane", choices=("all", "offline", "picture", "baseline"), default="all")
        parser.add_argument("--auth-file", default=os.environ.get("REDUCTION_TEST_DEEPSEEK_AUTH_FILE"))
        parser.add_argument("--timeout", default=1800, type=int)
        args = parser.parse_args(argv[1:])
        require(args.supervisor or args.package, "Supply --supervisor or --package")
        run(args)
    else:
        raise ValueError("Expected capture, prepare, verify, retain or run")


if __name__ == "__main__":
    main(sys.argv[1:])
