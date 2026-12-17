"""Release entry contracts; every channel, HTTP response and state file is a fixture."""
import fcntl
import hashlib
import json
import os
from pathlib import Path
import select
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from zipfile import ZipFile


@unittest.skipUnless(os.name == "posix" and shutil.which("bash"), "Requires the WSL/Linux release shell")
class ReleaseEntryTest(unittest.TestCase):
    candidate = "a" * 64
    version = "1.2.3"

    def setUp(self):
        work = tempfile.TemporaryDirectory(prefix="release-entry-")
        self.addCleanup(work.cleanup)
        self.work = Path(work.name)
        self.root = self.work / "project"
        self.bin = self.work / "bin"
        self.bin.mkdir()
        for name in ("dev/release", "dev/build", "dev/local", "dist"):
            (self.root / name).mkdir(parents=True)
        self.entry = self.root / "dev/release/release.sh"
        shutil.copyfile(Path(__file__).with_name("release.sh"), self.entry)
        shutil.copyfile(Path(__file__).parent.parent / "build/build-lock.sh",
                        self.root / "dev/build/build-lock.sh")
        for name in ("prepare_run.py", "release_state.py", "requirements.py", "requirements.env",
                     "update_placement.py", "release_failure.py"):
            shutil.copyfile(Path(__file__).with_name(name), self.entry.parent / name)
        (self.root / "dev/build/env.sh").write_text("# Fixture: no machine configuration.\n")
        # Doctor delegates to the shared checker; this contract test replaces external tools.
        (self.root / "dev/build/check-toolchain.sh").write_text("#!/bin/sh\nexit 0\n")
        (self.root / "dev/release/preflight.py").write_text("import sys\nsys.exit(0)\n")
        (self.root / "dev/local/keystore.properties").write_text("fixture only\n")
        self.state = self.work / "home/.local/state/reduction/channels"
        self.state.mkdir(parents=True,mode=0o700)
        self.calls = self.work / "calls.jsonl"
        self.public = self.work / "public-manifest.json"
        self.manifest = {"versionName": self.version, "versionCode": 123, "sha256": "b" * 64,
                         "apk": "Reduction-v1.2.3.apk"}
        self.public.write_bytes((json.dumps(self.manifest) + "\n\n").encode())
        self.seal = {"version": self.version, "code": 123, "channel": "beta", "android": "b" * 64,
                     "candidate": self.candidate, "manifest": hashlib.sha256(self.public.read_bytes()).hexdigest()}
        # The sealed ZIP keeps its release identity in bundle/release-id.txt and pins
        # every file through bundle/release-manifest.json. The installer records the
        # manifest digest in installation.json's Package, so the two can be compared.
        self.release_id = self.version + "-" + "a" * 32
        self.bundle_manifest = {
            "schema": 2, "channel": "beta", "releaseId": self.release_id,
            "sourceVersion": "c" * 64, "personalLibraryRecovery": 1,
            "files": {"lib/desktop.jar": "d" * 64, "shell/ReductionPet.exe": "e" * 64},
        }
        self.bundle_manifest_bytes = (json.dumps(self.bundle_manifest, sort_keys=True, indent=2)
                                      + "\n").encode()
        self.bundle_manifest_sha = hashlib.sha256(self.bundle_manifest_bytes).hexdigest()
        self.bundle_manifest_path = self.work / "bundle-manifest.json"
        self.bundle_manifest_path.write_bytes(self.bundle_manifest_bytes)
        self.machine_state = self.work / "machine.json"
        python = shlex.quote(sys.executable)
        stub = self.work / "fixture.py"
        stub.write_text('''import hashlib,json,os,pathlib,sys,time,zipfile
kind,*args=sys.argv[1:]
with open(os.environ["FIXTURE_CALLS"],"a") as f: f.write(json.dumps([kind,*args])+"\\n")
if kind=="channels" and args[0]=="internal" and os.environ.get("FIXTURE_BLOCK"):
    block=pathlib.Path(os.environ["FIXTURE_BLOCK"])
    block.parent.mkdir(parents=True,exist_ok=True)
    block.with_name(block.name+".ready").write_text("")
    while not block.with_name(block.name+".go").exists(): time.sleep(0.02)
if kind=="curl":
    if args[-1].endswith("/manifest.json"):
        sys.stdout.buffer.write(pathlib.Path(os.environ["FIXTURE_PUBLIC"]).read_bytes())
    elif args[-1].endswith("/downloads-contract.json"): print("{}")
    else: raise SystemExit("Unexpected fixture URL")
elif kind=="channels":
    evidence=os.environ.get("REDUCTION_TIMING_EVIDENCE")
    if evidence and args[0] in ("internal","prepare","quick"):
        directory=pathlib.Path(evidence)
        directory.mkdir(parents=True,exist_ok=True)
        with (directory/"phases.jsonl").open("w") as journal:
            journal.write(json.dumps({"event":"phase.start","name":"fixture.phase"})+"\\n")
            journal.write(json.dumps({"event":"phase.end","name":"fixture.phase","durationSeconds":1.25})+"\\n")
    if args[0]=="status": print("fixture-status"); raise SystemExit(0)
    if args[0]=="internal":
        candidate=os.environ.get("FIXTURE_CANDIDATE","a"*64)
        state=pathlib.Path(os.environ["HOME"])/".local/state/reduction/channels"
        folder=state/"internal"/candidate
        folder.mkdir(parents=True,exist_ok=True)
        record={"candidate":candidate,"versionName":"1.2.3","versionCode":123}
        if os.environ.get("FIXTURE_GATE_REUSED"):
            record["gateReused"]=os.environ["FIXTURE_GATE_REUSED"]
        (folder/"candidate.json").write_text(json.dumps(record))
        (state/"internal/latest.json").write_text(json.dumps(record))
        print(json.dumps(record)); raise SystemExit(0)
    if args[0]=="quick":
        state=pathlib.Path(os.environ["HOME"])/".local/state/reduction/channels"
        quick_exit=int(os.environ.get("FIXTURE_QUICK_EXIT","0"))
        if quick_exit:
            lane="desktop"
            log=state/"internal"/"quick"/"build-runs"/("a"*64)/"gradle.log"
            log.parent.mkdir(parents=True,exist_ok=True)
            log.write_text("> Task :platform:windows:installDist FAILED\\n"
                           "Execution failed for task ':platform:windows:installDist'.\\n"
                           "> "+os.environ.get("FIXTURE_QUICK_FAILURE","fixture build assertion")+"\\n")
            failure=state/"internal"/"quick"/"last-failure.json"
            failure.parent.mkdir(parents=True,exist_ok=True)
            failure.write_text(json.dumps({"candidate":"a"*64,"quick":True,"lane":lane,
                                           "log":str(log),"error":"Subprocess exited 1"}))
            print("fixture quick build failed",file=sys.stderr)
            raise SystemExit(quick_exit)
        channel="beta" if "--channel" in args and "beta" in args else "internal"
        version=os.environ.get("FIXTURE_VERSION","1.2.3")
        candidate=os.environ.get("FIXTURE_CANDIDATE","a"*64)
        folder=state/"internal"/"quick"/candidate
        folder.mkdir(parents=True,exist_ok=True)
        release=os.environ.get("FIXTURE_SEALED_RELEASE",version+"-"+"a"*32)
        package=folder/("Reduction-Windows-x64-v"+version+".zip")
        with zipfile.ZipFile(package,"w") as archive:
            archive.writestr("install-package.ps1","fixture installer is never interpreted")
            archive.writestr("bundle/release-id.txt",release)
            archive.writestr("bundle/release-manifest.json",
                             pathlib.Path(os.environ["FIXTURE_BUNDLE_MANIFEST"]).read_bytes())
        source=b"fixture quick source"
        (folder/"source.tar").write_bytes(source)
        record={"candidate":candidate,"quick":True,"channel":channel,"versionName":version,
                "versionCode":123,"desktopOnly":"--desktop-only" in args,
                "gate":{"task":":verifyRelease","outcome":"not-run"},
                "sourceTarSha256":hashlib.sha256(source).hexdigest(),
                "windows":{"name":package.name,
                           "sha256":hashlib.sha256(package.read_bytes()).hexdigest()},
                "windowsReceiptSha256":hashlib.sha256(b"fixture receipt").hexdigest()}
        (folder/"candidate.json").write_text(json.dumps(record))
        (folder.parent/"latest.json").write_text(json.dumps(record))
        if os.environ.get("FIXTURE_QUICK_NOISE"): print(os.environ["FIXTURE_QUICK_NOISE"])
        print(json.dumps(record)); raise SystemExit(0)
    if args[0]=="quick-check":
        raise SystemExit(int(os.environ.get("FIXTURE_COMPAT_EXIT","0")))
    if args[0]=="quick-checks":
        candidate=args[1]; group=args[2]
        state=pathlib.Path(os.environ["HOME"])/".local/state/reduction/channels"
        log=pathlib.Path(args[args.index("--log")+1]) if "--log" in args else state/"ship-try-"+group+".log"
        result=pathlib.Path(args[args.index("--result")+1]) if "--result" in args else None
        log.parent.mkdir(parents=True,exist_ok=True)
        log.write_text("fixture "+group+" log\\n")
        code=int(os.environ.get({"frontend":"FIXTURE_FRONTEND_EXIT","windows":"FIXTURE_WINDOWS_EXIT"}[group],"0"))
        task="chat-composer" if group=="frontend" else "CARD01"
        message=os.environ.get("FIXTURE_"+group.upper()+"_FAILURE","fixture assertion failed")
        record={"candidate":candidate,"group":group,"task":task,
                "outcome":"passed" if code==0 else "failed","log":str(log),
                "failures":[] if code==0 else [{"task":task,"message":message}]}
        if result is not None:
            result.parent.mkdir(parents=True,exist_ok=True)
            result.write_text(json.dumps(record))
        raise SystemExit(code)
    if args[0]=="quick-gate":
        candidate=args[1]
        state=pathlib.Path(os.environ["HOME"])/".local/state/reduction/channels"
        result=pathlib.Path(args[args.index("--result")+1]) if "--result" in args else None
        code=int(os.environ.get("FIXTURE_GATE_EXIT","0"))
        log=state/"ship-try-gate.log"
        log.parent.mkdir(parents=True,exist_ok=True)
        log.write_text("fixture gate log\\n")
        task=os.environ.get("FIXTURE_GATE_TASK",":verifyRelease")
        message=os.environ.get("FIXTURE_GATE_FAILURE","fixture gate failed")
        record={"candidate":candidate,"group":"verifyRelease","task":task,
                "outcome":"passed" if code==0 else "failed","log":str(log),
                "failures":[] if code==0 else [{"task":task,"message":message}]}
        if result is not None:
            result.parent.mkdir(parents=True,exist_ok=True)
            result.write_text(json.dumps(record))
        raise SystemExit(code)
    action,channel,version,flag,candidate,*extra=args
    assert flag=="--candidate"
    path=pathlib.Path(os.environ["HOME"])/".local/state/reduction/channels"/channel/version/"seal.json"
    if path.exists():
        if json.loads(path.read_text())["candidate"]!=candidate:
            raise SystemExit("This version already names a different sealed candidate")
    elif action=="prepare":
        path.parent.mkdir(parents=True)
        seal=json.loads(pathlib.Path(os.environ["FIXTURE_SEAL"]).read_text())
        seal.update(channel=channel,version=version,candidate=candidate)
        apk=path.parent/("Reduction-v"+version+".apk")
        apk.write_bytes(b"fixture apk")
        manifest={"versionName":version,"versionCode":seal["code"],"apk":apk.name,
                  "sha256":hashlib.sha256(apk.read_bytes()).hexdigest()}
        raw=json.dumps(manifest).encode()
        (path.parent/"manifest.json").write_bytes(raw)
        seal["manifest"]=hashlib.sha256(raw).hexdigest()
        package=path.parent/("Reduction-Windows-x64-v"+version+".zip")
        with zipfile.ZipFile(package,"w") as archive:
            archive.writestr("install-package.ps1","fixture installer is never interpreted")
            archive.writestr("bundle/release-id.txt",os.environ["FIXTURE_SEALED_RELEASE"])
            archive.writestr("bundle/release-manifest.json",
                             pathlib.Path(os.environ["FIXTURE_BUNDLE_MANIFEST"]).read_bytes())
        seal["windows"]=hashlib.sha256(package.read_bytes()).hexdigest()
        path.write_text(json.dumps(seal))
elif kind=="unzip":
    if "-p" in args:
        member=args[-1]
        with zipfile.ZipFile(args[1]) as archive:
            sys.stdout.buffer.write(archive.read(member))
    else:
        destination=pathlib.Path(args[args.index("-d")+1])
        with zipfile.ZipFile(args[1]) as archive:
            (destination/"install-package.ps1").write_bytes(archive.read("install-package.ps1"))
elif kind=="wslpath": print(args[-1])
elif kind=="powershell":
    machine=pathlib.Path(os.environ["FIXTURE_MACHINE_STATE"])
    if "-Recover" in args: raise SystemExit(int(os.environ.get("FIXTURE_RECOVER_EXIT","0")))
    if "-File" in args:
        pause=os.environ.get("FIXTURE_INSTALL_SLEEP")
        if pause: time.sleep(float(pause))
        code=int(os.environ.get("FIXTURE_INSTALL_EXIT","0"))
        if code==0:
            version=os.environ.get("FIXTURE_VERSION","1.2.3")
            installed=os.environ.get("FIXTURE_INSTALLED_RELEASE",version+"-"+"a"*32)
            running=os.environ.get("FIXTURE_RUNNING_RELEASE",installed)
            manifest=os.environ.get("FIXTURE_INSTALLED_MANIFEST",
                                    os.environ.get("FIXTURE_SEALED_MANIFEST_SHA",""))
            machine.write_text(json.dumps({"installed":installed,"running":running,
                "manifestSha256":manifest,"pendingRecovery":False,"backendUp":True,"port":1234}))
        raise SystemExit(code)
    if "-Command" in args:
        if any("DataDir" in str(arg) for arg in args):
            print(os.environ["FIXTURE_DATA_DIR"])
            raise SystemExit(0)
        if not machine.exists():
            print("desktop installation receipt is missing",file=sys.stderr)
            raise SystemExit(1)
        state=json.loads(machine.read_text())
        if not state.get("backendUp",True):
            print("desktop backend did not become ready",file=sys.stderr)
            raise SystemExit(1)
        print(json.dumps({"installed":state["installed"],
                          "manifestSha256":state.get("manifestSha256",""),
                          "pendingRecovery":state.get("pendingRecovery",False),
                          "port":state.get("port",1234),
                          "identity":{"releaseId":state["running"]}}))
    else: raise SystemExit("Unexpected fixture PowerShell call")
else: raise SystemExit("Unexpected fixture command: "+kind)
''')
        self.seal_input = self.work / "fixture-seal.json"
        self.seal_input.write_text(json.dumps(self.seal))
        for name in ("curl", "unzip", "wslpath", "powershell"):
            path = self.bin / name
            path.write_text(f"#!/bin/bash\nexec {python} {shlex.quote(str(stub))} {name} \"$@\"\n")
            path.chmod(0o755)
        # The channels replacement cannot reach the real publication module.
        (self.root / "dev/release/channels.sh").write_text(
            f"#!/bin/bash\nexec {python} {shlex.quote(str(stub))} channels \"$@\"\n")
        (self.bin / "python3").symlink_to(sys.executable)
        self.env = {**os.environ, "HOME": str(self.work / "home"),
                    "XDG_STATE_HOME": str(self.work / "home/.local/state"),
                    "PATH": str(self.bin) + ":/usr/bin:/bin", "FIXTURE_CALLS": str(self.calls),
                    "SystemRoot": os.environ.get("SystemRoot", r"C:\Windows"),
                    "FIXTURE_PUBLIC": str(self.public), "FIXTURE_SEAL": str(self.seal_input),
                    "FIXTURE_VERSION": self.version,
                    "FIXTURE_SEALED_RELEASE": self.release_id,
                    "FIXTURE_SEALED_MANIFEST_SHA": self.bundle_manifest_sha,
                    "FIXTURE_BUNDLE_MANIFEST": str(self.bundle_manifest_path),
                    "FIXTURE_MACHINE_STATE": str(self.machine_state),
                    "FIXTURE_DATA_DIR": str(self.work / "windows-data"),
                    "REDUCTION_WINDOWS_JAVA_HOME": "/fixture/jdk",
                    "REDUCTION_POWERSHELL": str(self.bin / "powershell"),
                    "REDUCTION_WINDOWS_TEMP": str(self.work / "installed")}
        for key in ("PYTHONHOME", "PYTHONPATH", "BASH_ENV", "ENV", "REDUCTION_BUILD_LOCK_HELD"):
            self.env.pop(key, None)

    def run_entry(self, *args, **env):
        return subprocess.run(["bash", str(self.entry), *args], cwd=self.root,
                              env={**self.env, **env}, capture_output=True, text=True, timeout=10)

    def observed(self):
        return [json.loads(row) for row in self.calls.read_text().splitlines()] if self.calls.exists() else []

    def git(self, *args):
        return subprocess.run(["git", "-c", "user.name=fixture", "-c", "user.email=fixture@localhost",
                               "-c", "commit.gpgSign=false", *args], cwd=self.root,
                              capture_output=True, text=True, check=True)

    def init_clean_repo(self, identity_candidate=None):
        self.git("init", "-b", "main")
        self.git("add", "-A")
        self.git("commit", "-m", "fixture")
        if identity_candidate is not None:
            # The fixture resolution needs only the two lookups ship uses to prove
            # the clean tree still names the candidate the internal stage sealed.
            (self.root / "dev/release/internal_build.py").write_text(
                f"def trusted_branch(root):\n    return 'main'\n"
                f"def source_id(records):\n    return {identity_candidate!r}\n")
            (self.root / "dev/release/source_archive.py").write_text(
                "def inventory(root):\n    return {}\n")
            self.git("add", "-A")
            self.git("commit", "-m", "fixture identity")

    def write_update_source(self, folder, seal):
        folder.mkdir(parents=True, exist_ok=True)
        apk = (f"Reduction-v{seal['version']}.apk").encode()
        (folder / apk.decode()).write_bytes(apk)
        manifest = {"versionName": seal["version"], "versionCode": seal["code"],
                    "apk": apk.decode(), "sha256": hashlib.sha256(apk).hexdigest()}
        raw = json.dumps(manifest).encode()
        (folder / "manifest.json").write_bytes(raw)
        seal["manifest"] = hashlib.sha256(raw).hexdigest()

    def save_seal(self, **changes):
        path = self.state / "beta" / self.version / "seal.json"
        path.parent.mkdir(parents=True, exist_ok=True)
        seal = {**self.seal, **changes}
        self.write_update_source(path.parent, seal)
        path.write_text(json.dumps(seal))
        return path

    def save_seal_at(self, channel, **changes):
        path = self.state / channel / self.version / "seal.json"
        path.parent.mkdir(parents=True, exist_ok=True)
        seal = {**self.seal, "channel": channel, **changes}
        self.write_update_source(path.parent, seal)
        path.write_text(json.dumps(seal))
        return path

    def install_fixture(self, channel="beta"):
        path = self.save_seal_at(channel)
        package = path.with_name(f"Reduction-Windows-x64-v{self.version}.zip")
        with ZipFile(package, "w") as archive:
            archive.writestr("install-package.ps1", "fixture installer is never interpreted")
            archive.writestr("bundle/release-id.txt", self.release_id)
            archive.writestr("bundle/release-manifest.json", self.bundle_manifest_bytes)
        seal = {**self.seal, "channel": channel, "windows": hashlib.sha256(package.read_bytes()).hexdigest()}
        self.write_update_source(path.parent, seal)
        path.write_text(json.dumps(seal))
        return path, package

    def write_machine(self, installed=None, running=None, manifest=None, pending=False, backend=True):
        installed = self.release_id if installed is None else installed
        running = installed if running is None else running
        manifest = self.bundle_manifest_sha if manifest is None else manifest
        self.machine_state.write_text(json.dumps({
            "installed": installed, "running": running, "manifestSha256": manifest,
            "pendingRecovery": pending, "backendUp": backend, "port": 1234}))
        return self.machine_state

    def test_missing_or_invalid_identity_stops_before_external_actions(self):
        for action in ("prepare",):
            for args in ((action,), (action, "beta", self.version),
                         (action, "beta", "../1.2.3", "--candidate", self.candidate),
                         (action, "beta", "01.2.3", "--candidate", self.candidate),
                         (action, "other", self.version, "--candidate", self.candidate),
                         (action, "beta", self.version, "--candidate", "bad"),
                         (action, "beta", self.version, "--candidate", self.candidate, "extra")):
                with self.subTest(args=args):
                    self.assertNotEqual(self.run_entry(*args).returncode, 0)
                    self.assertEqual(self.observed(), [])

    def test_prepare_forwards_exact_candidate_even_with_seal(self):
        path = self.save_seal()
        before = path.read_bytes()
        result = self.run_entry("prepare", "beta", self.version, "--candidate", self.candidate)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.observed()[-1], ["channels", "prepare", "beta", self.version,
                                               "--candidate", self.candidate])
        self.assertEqual(path.read_bytes(), before)

    def test_existing_seal_for_another_candidate_is_not_silently_reused(self):
        path = self.save_seal(candidate="d" * 64)
        before = path.read_bytes()
        result = self.run_entry("prepare", "beta", self.version, "--candidate", self.candidate)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("different sealed candidate", result.stderr)
        self.assertEqual(path.read_bytes(), before)
        self.assertFalse(any(row[0] == "channels" and row[1] == "status" for row in self.observed()))


    def test_ship_runs_doctor_internal_prepare_and_install(self):
        result = self.run_entry("ship", "beta", self.version)
        self.assertEqual(result.returncode, 0, result.stderr)
        lines = result.stdout.splitlines()
        stages = ("doctor", "internal", "prepare", "install")
        first = {stage: next(i for i, line in enumerate(lines) if line.startswith(stage + ":"))
                 for stage in stages}
        self.assertEqual([first[stage] for stage in stages], sorted(first[stage] for stage in stages))
        self.assertIn("install: ok", result.stdout)

    def test_ship_reports_stage_and_recorded_phase_wall_times(self):
        result = self.run_entry("ship", "beta", self.version)
        self.assertEqual(result.returncode, 0, result.stderr)
        for stage in ("doctor", "internal", "prepare", "install"):
            with self.subTest(stage=stage):
                self.assertIn(f"timing: {stage} ", result.stdout)
        self.assertIn("timing:   fixture.phase 1.250s", result.stdout)
        self.assertIn("timing: ship stage wall times", result.stdout)
        table = result.stdout.split("timing: ship stage wall times", 1)[1]
        self.assertIn("doctor", table)
        self.assertIn("internal", table)
        self.assertIn("prepare", table)

    def test_ship_prints_the_timing_table_after_a_failed_stage(self):
        result = self.run_entry("ship", "beta", self.version, FIXTURE_INSTALL_EXIT="1")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("timing: install ", result.stdout)
        self.assertIn("timing: ship stage wall times", result.stdout)
        table = result.stdout.split("timing: ship stage wall times", 1)[1]
        self.assertIn("install", table)

    def test_check_refuses_a_dirty_tree_and_names_the_files(self):
        self.init_clean_repo()
        (self.root / "dev/build/env.sh").write_text("# dirty fixture\n")
        result = self.run_entry("check")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("clean tree", result.stderr)
        self.assertIn("dev/build/env.sh", result.stderr)
        self.assertEqual(self.observed(), [])

    def test_check_seals_the_clean_candidate_and_ship_reuses_it(self):
        self.init_clean_repo(self.candidate)
        check = self.run_entry("check")
        self.assertEqual(check.returncode, 0, check.stderr)
        self.assertIn(f"check: candidate {self.candidate} sealed", check.stdout)
        self.assertEqual([row for row in self.observed() if row[0] == "channels"],
                         [["channels", "internal"]])
        self.assertTrue((self.state / "internal" / self.candidate / "candidate.json").is_file())
        before = len(self.observed())
        ship = self.run_entry("ship", "beta", self.version)
        self.assertEqual(ship.returncode, 0, ship.stderr)
        self.assertIn(f"internal: skipped (receipt matches candidate {self.candidate})", ship.stdout)
        actions = [row[1] for row in self.observed()[before:] if row[0] == "channels"]
        self.assertNotIn("internal", actions)
        self.assertEqual(actions, ["prepare"])

    def test_check_prints_the_reused_gate_receipt(self):
        self.init_clean_repo(self.candidate)
        receipt = str(self.state.parent / "gates" / self.candidate / ("a" * 64 + ".json"))
        check = self.run_entry("check", FIXTURE_GATE_REUSED=receipt)
        self.assertEqual(check.returncode, 0, check.stderr)
        self.assertIn(f"check: gate reused {receipt}", check.stdout)

    def test_check_forwards_no_gate_reuse_and_omits_the_reuse_line(self):
        self.init_clean_repo(self.candidate)
        check = self.run_entry("check", "--no-gate-reuse")
        self.assertEqual(check.returncode, 0, check.stderr)
        self.assertEqual([row for row in self.observed() if row[0] == "channels"],
                         [["channels", "internal", "--no-gate-reuse"]])
        self.assertNotIn("check: gate reused", check.stdout)

    def test_ship_refuses_a_seal_made_from_another_source_tree(self):
        self.init_clean_repo(self.candidate)
        path = self.save_seal(candidate="d" * 64)
        before = path.read_bytes()
        result = self.run_entry("ship", "beta", self.version)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("already sealed from candidate " + "d" * 64, result.stderr)
        self.assertIn("bump the version", result.stderr)
        self.assertEqual(path.read_bytes(), before)
        self.assertEqual([row for row in self.observed() if row[0] in ("channels", "powershell")], [])

    def test_ship_resumes_a_seal_made_from_this_source_tree(self):
        self.init_clean_repo(self.candidate)
        first = self.run_entry("ship", "beta", self.version, FIXTURE_INSTALL_EXIT="1")
        self.assertNotEqual(first.returncode, 0)
        second = self.run_entry("ship", "beta", self.version)
        self.assertEqual(second.returncode, 0, second.stderr)
        self.assertIn(f"internal: skipped (seal already names candidate {self.candidate})", second.stdout)

    def test_ship_install_failure_installs_nothing_and_gives_one_resume_line(self):
        result = self.run_entry("ship", "beta", self.version, FIXTURE_INSTALL_EXIT="1")
        self.assertNotEqual(result.returncode, 0)
        lines = [line for line in result.stderr.splitlines() if line.strip()]
        self.assertEqual(len(lines), 1, result.stderr)
        self.assertIn("install failed", lines[0])
        self.assertIn("nothing was installed", lines[0])
        self.assertIn(f"release.sh ship beta {self.version}", lines[0])
        self.assertEqual([row[1] for row in self.observed() if row[0] == "channels"],
                         ["internal", "prepare"])
        self.assertFalse((self.state / "beta" / self.version / "ship-install.json").exists())

    def test_ship_reruns_install_after_failure_then_skips_on_third_run(self):
        first = self.run_entry("ship", "beta", self.version, FIXTURE_INSTALL_EXIT="1")
        self.assertNotEqual(first.returncode, 0)
        before = len(self.observed())
        second = self.run_entry("ship", "beta", self.version)
        self.assertEqual(second.returncode, 0, second.stderr)
        self.assertEqual([row[1] for row in self.observed()[before:] if row[0] == "channels"], [])
        self.assertIn("install: ok", second.stdout)
        before = len(self.observed())
        third = self.run_entry("ship", "beta", self.version)
        self.assertEqual(third.returncode, 0, third.stderr)
        self.assertEqual([row for row in self.observed()[before:] if row[0] == "channels"], [])
        self.assertIn("install: skipped (receipt matches seal)", third.stdout)


    def test_ship_rejects_explicit_candidate_or_extra_arguments_before_external_actions(self):
        for args in (("ship",), ("ship", "beta"), ("ship", "beta", self.version, "--candidate", self.candidate),
                     ("ship", "beta", self.version, "extra")):
            with self.subTest(args=args):
                result = self.run_entry(*args)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(self.observed(), [])



    def test_invalid_minimum_code_is_rejected_before_doctor(self):
        for code in ("0", "-1", "01", "2147483648", "999999999999999999999", "abc"):
            with self.subTest(code=code):
                result = self.run_entry("prepare", "beta", self.version, "--candidate", self.candidate,
                                        "--minimum-version-code", code)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(self.observed(), [])

    def test_internal_and_status_only_forward_the_selected_phase(self):
        for action in ("internal", "status"):
            result = self.run_entry(action)
            self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.observed(), [["channels", "internal"], ["channels", "status"]])

    def test_quick_forwards_desktop_only_and_writes_no_seal(self):
        plain = self.run_entry("quick")
        self.assertEqual(plain.returncode, 0, plain.stderr)
        self.assertEqual(json.loads(plain.stdout.strip().splitlines()[-1])["gate"],
                         {"task": ":verifyRelease", "outcome": "not-run"})
        desktop = self.run_entry("quick", "--desktop-only")
        self.assertEqual(desktop.returncode, 0, desktop.stderr)
        self.assertEqual(self.observed(), [["channels", "quick"], ["channels", "quick", "--desktop-only"]])
        self.assertFalse(any(self.state.glob("beta/*/seal.json")))
        result = self.run_entry("quick", "--desktop-only", "extra")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("usage: release.sh quick", result.stderr)

    def test_try_reads_the_candidate_when_a_build_tool_prints_before_the_receipt(self):
        # On this machine wsl.exe writes a localhost notice to standard output during the build.
        result = self.run_entry("try", FIXTURE_QUICK_NOISE="wsl: a notice from a tool the build started")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads((self.state / "beta" / "try.json").read_text())["candidate"], "a" * 64)

    def test_try_installs_the_quick_candidate_before_running_the_gate(self):
        result = self.run_entry("try")
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.observed()
        quick = next(i for i, row in enumerate(calls) if row[:2] == ["channels", "quick"])
        install = next(i for i, row in enumerate(calls)
                       if row[0] == "powershell" and "-File" in row)
        gate = next(i for i, row in enumerate(calls) if row[:2] == ["channels", "quick-gate"])
        self.assertLess(quick, install)
        self.assertLess(install, gate)
        receipt = json.loads((self.state / "beta" / "try.json").read_text())
        self.assertEqual(receipt["gate"]["outcome"], "passed")
        self.assertIs(receipt["sealed"], False)
        self.assertIs(receipt["quick"], True)
        self.assertEqual(receipt["candidate"], self.candidate)
        self.assertEqual(receipt["releaseId"], self.release_id)
        self.assertIn("gate passed", result.stdout)
        self.assertIn("预览已装好，可以测了", result.stdout)
        self.assertIn("timing: quick ", result.stdout)
        self.assertIn("timing:   fixture.phase 1.250s", result.stdout)
        self.assertIn("timing: try stage wall times", result.stdout)

    def test_try_keeps_the_install_when_the_gate_fails(self):
        self.install_fixture()
        result = self.run_entry("try", FIXTURE_GATE_EXIT="1")
        self.assertNotEqual(result.returncode, 0)
        receipt = json.loads((self.state / "beta" / "try.json").read_text())
        self.assertEqual(receipt["gate"]["outcome"], "failed")
        self.assertTrue(self.machine_state.exists())
        self.assertEqual([row for row in self.observed()
                          if row[0] == "powershell" and "-Recover" in row], [])
        self.assertIn(f"install beta {self.version}", result.stderr)
        self.assertIn("kept", result.stderr)

    def test_try_quick_install_places_no_phone_update_files(self):
        result = self.run_entry("try")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse((self.work / "windows-data").exists())
        self.assertFalse(any(row[0] == "powershell" and any("DataDir" in str(arg) for arg in row)
                             for row in self.observed()))

    def test_try_stops_before_installing_when_beta_cannot_read_the_candidate(self):
        result = self.run_entry("try", FIXTURE_COMPAT_EXIT="1")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("cannot be installed", result.stderr)
        self.assertFalse(any(row[0] == "powershell" and "-File" in row for row in self.observed()))
        self.assertFalse(any(row[:2] == ["channels", "quick-gate"] for row in self.observed()))
        self.assertFalse((self.state / "beta" / "try.json").exists())

    def test_try_builds_with_deferred_checks_then_installs_before_running_checks(self):
        result = self.run_entry("try")
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.observed()
        quick = next(i for i, row in enumerate(calls) if row[:2] == ["channels", "quick"])
        self.assertIn("--defer-checks", calls[quick])
        install = next(i for i, row in enumerate(calls)
                       if row[0] == "powershell" and "-File" in row)
        groups = {row[3]: i for i, row in enumerate(calls) if row[:2] == ["channels", "quick-checks"]}
        gate = next(i for i, row in enumerate(calls) if row[:2] == ["channels", "quick-gate"])
        self.assertEqual(set(groups), {"frontend", "windows"})
        self.assertLess(quick, install)
        self.assertLess(install, min(groups.values()))
        self.assertLess(max(groups.values()), gate)
        lines = result.stdout.splitlines()
        ready = next(i for i, line in enumerate(lines) if "预览已装好，可以测了" in line)
        checks = next(i for i, line in enumerate(lines) if "post-install checks" in line)
        self.assertLess(ready, checks)
        receipt = json.loads((self.state / "beta" / "try.json").read_text())
        self.assertEqual(receipt["build"]["outcome"], "passed")
        self.assertEqual(receipt["install"]["outcome"], "passed")
        for group in ("frontend", "windows", "verifyRelease"):
            with self.subTest(group=group):
                self.assertEqual(receipt["checks"][group]["outcome"], "passed")
                self.assertTrue(Path(receipt["checks"][group]["log"]).is_file())
        self.assertEqual(receipt["gate"]["outcome"], "passed")
        self.assertEqual(receipt["releaseId"], self.release_id)

    def test_try_reports_the_real_reason_when_a_post_install_check_fails(self):
        self.install_fixture()
        result = self.run_entry("try", FIXTURE_WINDOWS_EXIT="1",
                                FIXTURE_WINDOWS_FAILURE="expected card body")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("CARD01", result.stderr)
        self.assertIn("expected card body", result.stderr)
        self.assertIn("ship-try-windows.log", result.stderr)
        self.assertIn(f"install beta {self.version}", result.stderr)
        receipt = json.loads((self.state / "beta" / "try.json").read_text())
        self.assertEqual(receipt["checks"]["frontend"]["outcome"], "passed")
        self.assertEqual(receipt["checks"]["windows"]["outcome"], "failed")
        self.assertEqual(receipt["checks"]["verifyRelease"]["outcome"], "passed")
        self.assertEqual(receipt["failures"][0]["task"], "CARD01")
        self.assertIn("expected card body", receipt["failures"][0]["message"])

    def test_try_prints_the_gate_failure_task_and_assertion(self):
        result = self.run_entry("try", FIXTURE_GATE_EXIT="1",
                                FIXTURE_GATE_TASK=":runtime:api:test",
                                FIXTURE_GATE_FAILURE="expected:<1> but was:<2>")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(":runtime:api:test", result.stderr)
        self.assertIn("expected:<1> but was:<2>", result.stderr)
        self.assertIn("ship-try-gate.log", result.stderr)
        receipt = json.loads((self.state / "beta" / "try.json").read_text())
        self.assertEqual(receipt["gate"]["outcome"], "failed")
        self.assertEqual(receipt["checks"]["verifyRelease"]["outcome"], "failed")
        self.assertEqual(receipt["checks"]["frontend"]["outcome"], "passed")
        self.assertEqual(receipt["checks"]["windows"]["outcome"], "passed")
        self.assertEqual(receipt["failures"][0]["task"], ":runtime:api:test")
        self.assertIn("expected:<1> but was:<2>", receipt["failures"][0]["message"])

    def test_try_records_a_build_failure_and_prints_the_real_reason(self):
        result = self.run_entry("try", FIXTURE_QUICK_EXIT="1",
                                FIXTURE_QUICK_FAILURE="Fixture build assertion")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(":platform:windows:installDist", result.stderr)
        self.assertIn("Fixture build assertion", result.stderr)
        self.assertIn("gradle.log", result.stderr)
        receipt = json.loads((self.state / "beta" / "try.json").read_text())
        self.assertEqual(receipt["build"]["outcome"], "failed")
        self.assertEqual(receipt["install"]["outcome"], "not-run")
        self.assertEqual(receipt["gate"]["outcome"], "not-run")
        self.assertFalse(any(row[0] == "powershell" for row in self.observed()))

    def test_try_records_an_install_failure_without_running_checks(self):
        result = self.run_entry("try", FIXTURE_INSTALL_EXIT="1")
        self.assertNotEqual(result.returncode, 0)
        receipt = json.loads((self.state / "beta" / "try.json").read_text())
        self.assertEqual(receipt["build"]["outcome"], "passed")
        self.assertEqual(receipt["install"]["outcome"], "failed")
        self.assertEqual(receipt["checks"]["frontend"]["outcome"], "not-run")
        self.assertEqual(receipt["checks"]["windows"]["outcome"], "not-run")
        self.assertEqual(receipt["gate"]["outcome"], "not-run")
        self.assertFalse(any(row[:2] in (["channels", "quick-checks"], ["channels", "quick-gate"])
                             for row in self.observed()))

    def test_ship_never_runs_quick_or_a_try_gate(self):
        result = self.run_entry("ship", "beta", self.version)
        self.assertEqual(result.returncode, 0, result.stderr)
        actions = [row[:2] for row in self.observed() if row[0] == "channels"]
        self.assertIn(["channels", "internal"], actions)
        self.assertIn(["channels", "prepare"], actions)
        self.assertNotIn(["channels", "quick"], actions)
        self.assertFalse(any(row[:2] == ["channels", "quick-gate"] for row in self.observed()))

    def test_release_actions_refuse_while_the_tree_is_frozen(self):
        lock = self.root / ".git/reduction-release.lock"
        lock.parent.mkdir()
        with lock.open("w") as held:
            fcntl.flock(held, fcntl.LOCK_EX | fcntl.LOCK_NB)
            for args in (("internal",),
                         ("prepare", "beta", self.version, "--candidate", self.candidate),
                         ("install", "beta", self.version),
                         ("try",),
                         ("background", "internal")):
                with self.subTest(args=args):
                    result = self.run_entry(*args)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn("a release is running; do not modify the tree", result.stderr)
            self.assertEqual(self.observed(), [])
        result = self.run_entry("status")
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_ship_holds_the_release_lock_for_its_whole_run(self):
        hook = Path(__file__).resolve().parents[2] / ".githooks/pre-commit"
        if not hook.is_file():
            self.skipTest("not-run: .githooks/pre-commit is not part of this source tree")
        self.init_clean_repo()
        block = self.work / "ship-block"
        env = {**self.env, "FIXTURE_BLOCK": str(block)}
        process = subprocess.Popen(["bash", str(self.entry), "ship", "beta", self.version],
                                   cwd=self.root, env=env, stdout=subprocess.PIPE,
                                   stderr=subprocess.PIPE, text=True)

        def require_free():
            return subprocess.run(
                ["bash", "-c", f'. {shlex.quote(str(self.entry))}; require_release_lock_free'],
                cwd=self.root, env=env, capture_output=True, text=True)

        try:
            ready = block.with_name(block.name + ".ready")
            deadline = time.monotonic() + 30
            while not ready.exists() and process.poll() is None and time.monotonic() < deadline:
                time.sleep(0.02)
            self.assertTrue(ready.exists(), "ship never reached the internal stage")
            inside = require_free()
            self.assertNotEqual(inside.returncode, 0)
            self.assertIn("a release is running; do not modify the tree", inside.stderr)
            hooked = subprocess.run(["bash", str(hook)], cwd=self.root, env=env,
                                    capture_output=True, text=True)
            self.assertEqual(hooked.returncode, 1, hooked.stderr)
            self.assertIn("a release is running; do not modify the tree", hooked.stderr)
            second = self.run_entry("ship", "beta", self.version)
            self.assertNotEqual(second.returncode, 0)
            self.assertIn("a release is running; do not modify the tree", second.stderr)
        finally:
            block.with_name(block.name + ".go").write_text("")
        out, err = process.communicate(timeout=60)
        self.assertEqual(process.returncode, 0, err)
        self.assertIn("install: ok", out)
        after = require_free()
        self.assertEqual(after.returncode, 0, after.stderr)
        hooked = subprocess.run(["bash", str(hook)], cwd=self.root, env=env,
                                capture_output=True, text=True)
        self.assertEqual(hooked.returncode, 0, hooked.stderr)

    def test_internal_stage_waits_for_the_machine_build_lock(self):
        lock = Path(self.env["XDG_STATE_HOME"]) / "reduction/build.lock"
        lock.parent.mkdir(parents=True, exist_ok=True)
        with lock.open("w") as held:
            fcntl.flock(held, fcntl.LOCK_EX | fcntl.LOCK_NB)
            process = subprocess.Popen(["bash", str(self.entry), "internal"], cwd=self.root,
                                       env=self.env, stdout=subprocess.PIPE,
                                       stderr=subprocess.PIPE, text=True)
            try:
                readable, _, _ = select.select([process.stderr], [], [], 30)
                self.assertTrue(readable, "the internal stage never reported the build lock")
                line = process.stderr.readline()
                self.assertIn("build-lock: waiting for another build to release", line)
                self.assertIsNone(process.poll(), "the internal stage did not wait for the lock")
                self.assertEqual(self.observed(), [])
            finally:
                fcntl.flock(held, fcntl.LOCK_UN)
        out, err = process.communicate(timeout=60)
        self.assertEqual(process.returncode, 0, err)
        self.assertEqual([row for row in self.observed() if row[0] == "channels"],
                         [["channels", "internal"]])

    def test_build_lock_is_reentrant_for_nested_release_stages(self):
        build = shlex.quote(str(self.root / "dev/build/build-lock.sh"))
        nested = shlex.quote(f". {build}; with_build_lock true")
        result = subprocess.run(["bash", "-c", f". {build}; with_build_lock bash -c {nested}"],
                                cwd=self.root, env=self.env, capture_output=True, text=True,
                                timeout=20)
        self.assertEqual(result.returncode, 0, result.stderr)


    def test_doctor_creates_missing_lock_directory(self):
        (self.root / "dist").rmdir()
        result = self.run_entry("doctor")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((self.root / "dist/.publish.lock").is_file())

    def test_doctor_dist_creation_failure_is_not_reported_as_lock_contention(self):
        (self.root / "dist").rmdir()
        (self.root / "dist").write_text("fixture obstruction")
        result = self.run_entry("doctor")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("cannot create release lock directory", result.stderr)
        self.assertNotIn("another release", result.stderr)
        self.assertEqual(self.observed(), [])

    def test_recovered_install_failure_stays_failed_without_health_check(self):
        self.install_fixture()
        result = self.run_entry("install", "beta", self.version, FIXTURE_INSTALL_EXIT="1")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("recovery completed but target installation is not complete", result.stderr)
        calls = [row for row in self.observed() if row[0] == "powershell"]
        installs = [row for row in calls if "-File" in row]
        self.assertEqual(len(installs), 2)
        self.assertNotIn("-Recover", installs[0])
        self.assertIn("-Recover", installs[1])
        # The pre-install probe happens before the installer; a failed activation
        # must never be followed by the health check.
        started = min(i for i, row in enumerate(calls) if "-File" in row)
        self.assertFalse(any("-Command" in row for row in calls[started:]))
        self.assertNotIn("desktop: ready", result.stdout)

    def test_failed_recovery_remains_pending_without_health_check(self):
        self.install_fixture()
        result = self.run_entry("install", "beta", self.version,
                                FIXTURE_INSTALL_EXIT="1", FIXTURE_RECOVER_EXIT="1")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("recovery remains pending", result.stderr)
        calls = [row for row in self.observed() if row[0] == "powershell"]
        started = min(i for i, row in enumerate(calls) if "-File" in row)
        self.assertFalse(any("-Command" in row for row in calls[started:]))

    def test_successful_install_checks_health_without_recovery(self):
        self.install_fixture()
        result = self.run_entry("install", "beta", self.version)
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = [row for row in self.observed() if row[0] == "powershell"]
        installs = [i for i, row in enumerate(calls) if "-File" in row]
        self.assertEqual(len(installs), 1)
        self.assertTrue(any("-Command" in row for row in calls[:installs[0]]))
        self.assertTrue(any("-Command" in row for row in calls[installs[0] + 1:]))
        self.assertFalse(any("-Recover" in row for row in calls))

    def test_install_places_phone_files_in_the_data_directory_powershell_names_with_crlf(self):
        # PowerShell ends the line it prints with CR LF. A kept CR names a sibling directory
        # the desktop never serves from.
        self.install_fixture()
        data = self.work / "windows-data"
        result = self.run_entry("install", "beta", self.version, FIXTURE_DATA_DIR=str(data) + "\r")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((data / "updates" / "beta" / "manifest.json").is_file())
        self.assertEqual([path.name for path in self.work.iterdir() if "\r" in path.name], [])

    def test_install_uses_the_seal_without_a_publication_receipt(self):
        path, _ = self.install_fixture()
        self.assertFalse(path.with_name("verified.json").exists())
        result = self.run_entry("install", "beta", self.version)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("install: beta 1.2.3", result.stdout)

    def test_install_skips_when_the_sealed_release_is_installed_and_running(self):
        self.install_fixture()
        self.write_machine()
        result = self.run_entry("install", "beta", self.version)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"install: skipped ({self.release_id} is installed and running)", result.stdout)
        self.assertFalse(any("-File" in row for row in self.observed() if row[0] == "powershell"))
        before = len(self.observed())
        ship = self.run_entry("ship", "beta", self.version)
        self.assertEqual(ship.returncode, 0, ship.stderr)
        self.assertIn("install: ok", ship.stdout)
        self.assertEqual([row for row in self.observed()[before:] if row[0] == "channels"], [])
        self.assertFalse(any("-File" in row for row in self.observed()[before:]
                             if row[0] == "powershell"))

    def test_install_runs_when_the_backend_reports_another_release(self):
        self.install_fixture()
        self.write_machine(running=self.version + "-" + "b" * 32)
        result = self.run_entry("install", "beta", self.version)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("install: beta 1.2.3", result.stdout)
        self.assertNotIn("install: skipped", result.stdout)
        self.assertTrue(any("-File" in row for row in self.observed() if row[0] == "powershell"))

    def test_install_runs_when_the_backend_is_not_answering(self):
        self.install_fixture()
        self.write_machine(backend=False)
        result = self.run_entry("install", "beta", self.version)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("install: beta 1.2.3", result.stdout)
        self.assertNotIn("install: skipped", result.stdout)
        self.assertTrue(any("-File" in row for row in self.observed() if row[0] == "powershell"))

    def test_installer_that_does_not_exit_is_bounded_without_recovery(self):
        # The installer finished its work but never returned. The stage must report the
        # installer's own bounded wait, print the health probe, and never run recovery.
        self.install_fixture()
        self.write_machine(running=self.version + "-" + "b" * 32)
        result = self.run_entry("install", "beta", self.version, FIXTURE_INSTALL_SLEEP="30",
                                REDUCTION_INSTALL_TIMEOUT_SECONDS="1")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("installer did not exit", result.stdout)
        self.assertIn("health probe:", result.stdout)
        self.assertIn(self.version + "-" + "b" * 32, result.stdout)
        calls = [row for row in self.observed() if row[0] == "powershell"]
        installed = [row for row in calls if "-File" in row]
        self.assertEqual(len(installed), 1)
        self.assertFalse(any("-Recover" in row for row in calls))

    def test_install_runs_when_an_activation_recovery_is_pending(self):
        self.install_fixture()
        self.write_machine(pending=True)
        result = self.run_entry("install", "beta", self.version)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("install: beta 1.2.3", result.stdout)
        self.assertNotIn("install: skipped", result.stdout)
        self.assertTrue(any("-File" in row for row in self.observed() if row[0] == "powershell"))

    def test_install_runs_when_the_installed_release_differs_from_the_sealed_bundle(self):
        self.install_fixture()
        other = self.version + "-" + "b" * 32
        self.write_machine(installed=other, running=other)
        result = self.run_entry("install", "beta", self.version)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("install: beta 1.2.3", result.stdout)
        self.assertNotIn("install: skipped", result.stdout)
        self.assertTrue(any("-File" in row for row in self.observed() if row[0] == "powershell"))

    def test_install_rejects_a_missing_seal_before_unpacking(self):
        package = self.state / "beta" / self.version / f"Reduction-Windows-x64-v{self.version}.zip"
        package.parent.mkdir(parents=True)
        package.write_bytes(b"sealed bytes are not the point")
        result = self.run_entry("install", "beta", self.version)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("missing seal", result.stderr)
        self.assertEqual(self.observed(), [])

    def test_install_rejects_a_backend_from_another_release(self):
        self.install_fixture()
        result = self.run_entry("install", "beta", self.version,
                                FIXTURE_RUNNING_RELEASE="1.2.2-" + "b" * 32)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("1.2.2", result.stderr)
        self.assertIn(self.version, result.stderr)

    def test_install_rejects_a_receipt_from_another_version(self):
        self.install_fixture()
        result = self.run_entry("install", "beta", self.version,
                                FIXTURE_INSTALLED_RELEASE="1.2.2-" + "b" * 32,
                                FIXTURE_RUNNING_RELEASE="1.2.2-" + "b" * 32)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("1.2.2", result.stderr)
        self.assertIn(self.version, result.stderr)

    def test_install_rejects_wrong_target_or_changed_zip_before_unpacking(self):
        seal, package = self.install_fixture()
        original = seal.read_bytes()
        for key in ("version", "channel"):
            with self.subTest(key=key):
                data = json.loads(original)
                data[key] = "wrong"
                seal.write_text(json.dumps(data))
                result = self.run_entry("install", "beta", self.version)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("installation target differs from seal", result.stderr)
                self.assertEqual(self.observed(), [])
        seal.write_bytes(original)
        package.write_bytes(package.read_bytes() + b"changed")
        result = self.run_entry("install", "beta", self.version)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Windows ZIP digest differs from seal", result.stderr)
        self.assertEqual(self.observed(), [])



    def test_stable_installs_into_stable_directory(self):
        self.install_fixture("stable")
        result = self.run_entry("install", "stable", self.version)
        self.assertEqual(result.returncode, 0, result.stderr)
        health = [row for row in self.observed() if row[0] == "powershell" and "-Command" in row][-1]
        command = " ".join(health)
        self.assertIn("Reduction", command)
        self.assertNotIn("Reduction-beta", command)

    def test_stable_passes_channel_validation_but_unknown_channels_do_not(self):
        result = self.run_entry("install", "stable", self.version)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("missing Windows ZIP", result.stderr)
        self.assertNotIn("channel must be", result.stderr)
        result = self.run_entry("install", "other", self.version)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("channel must be beta or stable", result.stderr)

    def test_removed_trial_channel_is_rejected_before_external_actions(self):
        result = self.run_entry("prepare", "trial", self.version, "--candidate", self.candidate)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("channel must be beta or stable", result.stderr)
        self.assertEqual(self.observed(), [])


    def test_background_forwards_toolchain_windows_and_browser_environment(self):
        calls = self.work / "systemd-run-calls"
        systemd_run = self.bin / "systemd-run"
        systemd_run.write_text('#!/bin/bash\nprintf "%s\\n" "$@" > "$FIXTURE_SYSTEMD_CALLS"\n')
        systemd_run.chmod(0o755)
        systemctl = self.bin / "systemctl"
        systemctl.write_text("#!/bin/sh\necho inactive\n")
        systemctl.chmod(0o755)
        expected = {
            "REDUCTION_WINDOWS_JAVA_RUNTIME": "/fixture/jre",
            "REDUCTION_WINDOWS_CARD_PYTHON": "/fixture/card-python",
            "REDUCTION_WINDOWS_CARD_NODE": "/fixture/card-node",
            "REDUCTION_WINDOWS_POWERSHELL": "/fixture/powershell",
            "CHROME_PATH": "/fixture/chrome",
            "GRADLE_USER_HOME": "/fixture/gradle-home",
            "REDUCTION_TEST_JAVA": "/fixture/java",
            "REDUCTION_MODEL_CACHE": "/fixture/models",
            "REDUCTION_ANDROID_KEYSTORE_PROPERTIES": "/fixture/keystore.properties",
        }
        result = self.run_entry("background", "internal", FIXTURE_SYSTEMD_CALLS=str(calls), **expected)
        self.assertEqual(result.returncode, 0, result.stderr)
        setenv = {row.removeprefix("--setenv=") for row in calls.read_text().splitlines()
                  if row.startswith("--setenv=")}
        for name, value in expected.items():
            with self.subTest(name=name):
                self.assertIn(f"{name}={value}", setenv)

    def test_install_rejects_a_version_code_sealed_by_another_channel(self):
        self.install_fixture("beta")
        self.save_seal_at("stable", code=self.seal["code"])
        result = self.run_entry("install", "beta", self.version)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("same version code cannot appear in two channels", result.stderr)
        self.assertEqual(self.observed(), [])


if __name__ == "__main__":
    unittest.main()
