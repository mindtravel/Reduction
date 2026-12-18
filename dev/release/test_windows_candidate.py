import contextlib
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from zipfile import ZipFile, ZipInfo

import windows_candidate as windows
import windows_checks
from verify_windows_receipts import REQUIRED


def digest(data):
    return hashlib.sha256(data).hexdigest()


class WindowsCandidateTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.output = self.root / "private"
        self.dist = self.root / "distribution"
        (self.dist / "lib").mkdir(parents=True)
        self.installer = self.root / "platform/windows/install-package.ps1"
        self.installer.parent.mkdir(parents=True)
        self.installer.write_bytes(b"fixture installer")
        contents = (windows.sha(self.installer) + "  platform/windows/install-package.ps1").encode()
        self.fingerprint = digest(contents)
        self.jar = self.dist / "lib/desktop.jar"
        with ZipFile(self.jar, "w") as jar:
            jar.writestr("reduction-source-manifest.txt", contents)
            jar.writestr("reduction-source-version.txt", self.fingerprint)
        self.checker = self.root / "dev/release/run-windows-candidate.ps1"
        self.checker.parent.mkdir(parents=True)
        self.checker.write_bytes(b"fixture checker")
        self.zip_channel = None
        self.zip_installer = self.installer.read_bytes()
        self.check_digest = None

    def run_checker(self, source, dist, stage, version, channel, **kwargs):
        archive = stage / f"Reduction-Windows-x64-v{version}.zip"
        release = version + "-" + "a" * 32
        manifest = json.dumps(dict(schema=2, releaseId=release, sourceVersion=self.fingerprint,
                                   channel=self.zip_channel or channel, files={"lib/desktop.jar": windows.sha(self.jar)})).encode()
        with ZipFile(archive, "w") as z:
            z.writestr("bundle/release-manifest.json", manifest)
            z.writestr("install-package.ps1", self.zip_installer)
            z.write(self.jar, "bundle/lib/desktop.jar")
        for suite, checks in REQUIRED.items():
            record = dict(schema=1, suite=suite, checks=list(checks), manifestSha256=digest(manifest),
                          sourceVersion=self.fingerprint, packageSha256=self.check_digest or windows.sha(archive), releaseId=release)
            (stage / (suite.lower() + ".json")).write_text(json.dumps(record))

    def build(self, **kwargs):
        return windows.build_windows(self.root, self.dist, self.output, "1.2.3", "internal", **kwargs)

    def test_native_receipts_bind_exact_bytes_and_retry_reuses_zip(self):
        with patch.object(windows, "run_native", side_effect=self.run_checker) as run:
            archive = self.build(source_version=self.fingerprint)
            self.assertEqual(archive, self.build())
            self.assertEqual(run.call_count, 1)
            receipt = json.loads((self.output / "windows-receipt.json").read_bytes())
            self.assertEqual(receipt["packageSha256"], windows.sha(archive))
            self.assertEqual(set(receipt["checks"]), set.union(*REQUIRED.values()))
            with archive.open("ab") as stream:
                stream.write(b"changed")
            with self.assertRaisesRegex(ValueError, "final ZIP bytes"):
                self.build()
            self.assertEqual(run.call_count, 1)

    def test_reject_wrong_channel_installer_receipt_and_existing_unverified_zip(self):
        with patch.object(windows, "run_native", side_effect=self.run_checker):
            self.zip_channel = "beta"
            with self.assertRaisesRegex(ValueError, "channel or version"):
                self.build()
            self.zip_channel = None
            self.zip_installer = b"another checkout"
            with self.assertRaisesRegex(ValueError, "external installer"):
                self.build()
            self.zip_installer = self.installer.read_bytes()
            self.check_digest = "b" * 64
            with self.assertRaisesRegex(ValueError, "final ZIP bytes"):
                self.build()
            existing = self.output / "Reduction-Windows-x64-v1.2.3.zip"
            existing.write_bytes(b"another candidate")
            with self.assertRaisesRegex(ValueError, "same-name"):
                self.build()
            self.assertEqual(existing.read_bytes(), b"another candidate")

    def test_verifies_frozen_sources_against_distribution_and_requested_commit(self):
        def git(*args):
            return subprocess.check_output(["git", *args], cwd=self.root, text=True).strip()
        verification_inputs = [
            "dev/checks/package.json", "dev/checks/support/desktop/fixture.cjs",
            "dev/checks/integration/journey.mjs", "dev/checks/dev/build/catalog.test.mjs",
            "dev/checks/platform/windows/windows-contracts.ps1",
            "dev/checks/platform/windows/checks.json",
        ]
        for name in verification_inputs:
            target = self.root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(b"committed verification input")
        git("init", "-q")
        git("add", "platform", "dev")
        git("-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", "commit", "-qm", "fixture")
        commit = git("rev-parse", "HEAD")
        with patch.object(windows, "run_native", side_effect=self.run_checker):
            self.build(commit=commit, source_version=self.fingerprint)
            for name in verification_inputs:
                with self.subTest(name=name):
                    target = self.root / name
                    target.write_bytes(b"changed verification input")
                    with self.assertRaisesRegex(ValueError, "differs from Git commit"):
                        self.build(commit=commit)
                    target.write_bytes(b"committed verification input")
            self.checker.write_bytes(b"another checker")
            with self.assertRaisesRegex(ValueError, "differs from Git commit"):
                self.build(commit=commit)
            self.installer.write_bytes(b"another installer")
            with self.assertRaisesRegex(ValueError, "Frozen Windows build input differs"):
                self.build()

    def test_deferred_checks_build_the_package_without_running_checks(self):
        def build_only(source, distribution, stage, version, channel, **kwargs):
            self.assertIs(kwargs.get("checks"), False)
            archive = stage / f"Reduction-Windows-x64-v{version}.zip"
            release = version + "-" + "a" * 32
            manifest = json.dumps(dict(schema=2, releaseId=release, sourceVersion=self.fingerprint,
                                       channel=channel, files={"lib/desktop.jar": windows.sha(self.jar)})).encode()
            with ZipFile(archive, "w") as z:
                z.writestr("bundle/release-manifest.json", manifest)
                z.writestr("install-package.ps1", self.zip_installer)
                z.write(self.jar, "bundle/lib/desktop.jar")

        with patch.object(windows, "run_native", side_effect=build_only) as run, \
                patch("windows_checks.run", side_effect=AssertionError("checks must be deferred")):
            archive = self.build(source_version=self.fingerprint, checks=False)
        self.assertEqual(run.call_args.kwargs["checks"], False)
        receipt = json.loads((self.output / "windows-receipt.json").read_bytes())
        self.assertEqual(receipt["checksOutcome"], "not-run")
        self.assertEqual(receipt["checks"], [])
        self.assertEqual(receipt["suites"], [])
        self.assertEqual(receipt["packageSha256"], windows.sha(archive))

    def test_build_environment_exports_the_separate_windows_jdk(self):
        if shutil.which("bash") is None or shutil.which("python3") is None:
            self.skipTest("Release shell environment check needs Bash and Python 3")
        script = self.root / "dev/build/env.sh"
        script.parent.mkdir(parents=True)
        shutil.copyfile(Path(__file__).resolve().parents[2] / "dev/build/env.sh", script)
        for name in ("dev/local/local.env", "local.env"):
            with self.subTest(location=name):
                environment = self.root / name
                environment.parent.mkdir(parents=True, exist_ok=True)
                environment.write_text("REDUCTION_WINDOWS_JAVA_HOME='/fixture/Windows JDK 17'\n")
                output = subprocess.check_output(["bash", "-c",
                    '''source "$1"; python3 -c 'import os; print(os.environ["REDUCTION_WINDOWS_JAVA_HOME"])' ''',
                    "fixture", str(script)], text=True)
                self.assertEqual(output.strip(), "/fixture/Windows JDK 17")
                environment.unlink()

    def resume_fixture(self, failures):
        for check in windows_checks.CHECKS:
            for name in check.scripts:
                path = self.root / name
                if path == self.installer:
                    continue  # The frozen installer is bound by the JAR manifest.
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(name + "\n")
        state = self.root / "check-state"
        keep = self.root / "state/beta/.windows-packages"
        powershell = self.root / "powershell.exe"
        powershell.write_bytes(b"fixture")
        built, executed = [], []

        def write_package(path, source_version, release_id):
            manifest = json.dumps(dict(schema=2, releaseId=release_id, sourceVersion=source_version,
                                       channel="internal", files={"lib/desktop.jar": windows.sha(self.jar)})).encode()
            with ZipFile(path, "w") as archive:
                archive.writestr(ZipInfo("bundle/release-manifest.json"), manifest)
                archive.writestr(ZipInfo("install-package.ps1"), self.zip_installer)
                archive.write(self.jar, "bundle/lib/desktop.jar")

        def build(command, **kwargs):
            stage = Path(command[command.index("-OutputDir") + 1])
            archive = stage / "Reduction-Windows-x64-v1.2.3.zip"
            write_package(archive, self.fingerprint, "1.2.3-" + "a" * 32)
            (stage / "windows-build.json").write_text(json.dumps(
                dict(schema=1, archive=archive.name, javaHome=r"C:\Windows JDK")))
            built.append(archive)
            return subprocess.CompletedProcess(command, 0)

        def execute(check, evidence, command, env, timeout):
            executed.append(check.id)
            package = Path(command[command.index("-Package") + 1])
            identity = windows_checks.package_identity(package)
            digest = windows_checks.scripts_sha256(self.root, check.scripts)
            if check.id in failures:
                return 1, "".join("detail %d\n" % number for number in range(5))
            target = evidence / "checks"
            target.mkdir(parents=True, exist_ok=True)
            (target / (check.id + ".json")).write_text(json.dumps(
                dict(schema=1, check=check.id, **identity, scriptsSha256=digest,
                     completedUtc="2026-12-04T00:00:00Z")))
            return 0, "PASS " + check.id

        return dict(keep=keep, failures=failures, built=built, executed=executed,
                    write_package=write_package, powershell=powershell, build=build, execute=execute,
                    env={"REDUCTION_WINDOWS_CHECKS_STATE": str(state), "REDUCTION_WINDOWS_CHECKS": "",
                         "REDUCTION_WINDOWS_JAVA_HOME": r"C:\Windows JDK"})

    def resume_patches(self, fixture):
        return (patch.dict(os.environ, fixture["env"]),
                patch.object(windows, "load_requirements",
                             return_value={"REDUCTION_POWERSHELL": str(fixture["powershell"])}),
                patch.object(windows, "native", side_effect=str),
                patch.object(windows_checks, "_windows_path", side_effect=str),
                patch.object(windows.subprocess, "run", side_effect=fixture["build"]))

    def test_failed_package_is_kept_then_resumed_without_rebuilding(self):
        fixture = self.resume_fixture({"INSTALL01"})
        with contextlib.ExitStack() as stack:
            for entered in self.resume_patches(fixture):
                stack.enter_context(entered)
            with self.assertRaisesRegex(windows.WindowsCheckFailure,
                                        "INSTALL01: detail 2 / detail 3 / detail 4"):
                self.build(keep=fixture["keep"], execute=fixture["execute"])
            self.assertEqual(len(fixture["built"]), 1)
            self.assertEqual(set(fixture["executed"]), {check.id for check in windows_checks.CHECKS})
            self.assertEqual(len(list(fixture["keep"].rglob("*.zip"))), 1)
            fixture["executed"].clear()
            fixture["failures"].clear()
            archive = self.build(keep=fixture["keep"], execute=fixture["execute"])
            self.assertEqual(len(fixture["built"]), 1)
            self.assertEqual(fixture["executed"], ["INSTALL01"])
            self.assertTrue(archive.is_file())
            self.assertEqual(list(fixture["keep"].rglob("*.zip")), [])

    def test_kept_package_with_the_wrong_identity_is_discarded_and_rebuilt(self):
        fixture = self.resume_fixture({"INSTALL01"})
        with contextlib.ExitStack() as stack:
            for entered in self.resume_patches(fixture):
                stack.enter_context(entered)
            with self.assertRaises(windows.WindowsCheckFailure):
                self.build(keep=fixture["keep"], execute=fixture["execute"])
            kept = next(fixture["keep"].rglob("*.zip"))
            fixture["write_package"](kept, "0" * 64, "1.2.3-" + "b" * 32)
            fixture["executed"].clear()
            fixture["failures"].clear()
            archive = self.build(keep=fixture["keep"], execute=fixture["execute"])
            self.assertEqual(len(fixture["built"]), 2)
            self.assertEqual(fixture["executed"], ["INSTALL01"])
            self.assertTrue(archive.is_file())
            self.assertEqual(list(fixture["keep"].rglob("*.zip")), [])


class WindowsCandidateToolchainTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ps = Path(os.environ.get("REDUCTION_WINDOWS_POWERSHELL",
            "/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"))
        if not cls.ps.is_file() or shutil.which("wslpath") is None:
            raise unittest.SkipTest("Native candidate toolchain checks require Windows PowerShell through WSL")
        cls.repo = Path(__file__).resolve().parents[2]
        win_temp = subprocess.check_output([str(cls.ps), "-NoProfile", "-NonInteractive", "-Command",
            "[IO.Path]::GetTempPath()"], text=True).strip()
        posix_temp = subprocess.check_output(["wslpath", "-u", win_temp], text=True).strip()
        cls.temp = TemporaryDirectory(prefix="rd-jdk-fixture-", dir=posix_temp)
        cls.addClassCleanup(cls.temp.cleanup)
        cls.root = Path(cls.temp.name)
        cls.jdk = cls.root / "JDK with spaces"
        (cls.jdk / "bin").mkdir(parents=True)
        compile_script = cls.root / "compiler-fixture.ps1"
        compile_script.write_text(r'''param([string]$Output)
$ErrorActionPreference = 'Stop'
Add-Type -OutputType ConsoleApplication -OutputAssembly $Output -TypeDefinition @'
using System;
using System.IO;
public class JavacFixture {
    public static int Main(string[] args) {
        if (args.Length != 1 || args[0] != "-version") return 4;
        string capture = Environment.GetEnvironmentVariable("REDUCTION_TOOLCHAIN_TEST_VERSION_CALLS");
        if (!String.IsNullOrEmpty(capture)) File.AppendAllText(capture, "version-checked\n");
        Console.WriteLine(Environment.GetEnvironmentVariable("REDUCTION_TOOLCHAIN_TEST_VERSION") ?? "javac 17.0.0-fixture");
        return 0;
    }
}
'@
''')
        subprocess.run([str(cls.ps), "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
            "-File", windows.native(compile_script), "-Output", windows.native(cls.jdk / "bin/javac.exe")],
            check=True, capture_output=True, text=True)

    def setUp(self):
        temp = TemporaryDirectory(prefix="case-", dir=self.root)
        self.addCleanup(temp.cleanup)
        self.case = Path(temp.name)
        self.source = self.case / "source"
        self.stage = self.case / "output"
        self.dist = self.case / "distribution"
        self.work = self.case / "scratch"
        self.jre = self.case / "JRE without compiler"
        self.capture = self.case / "package-arguments.json"
        for folder in (self.source / "dev/release", self.source / "dev/checks/platform/windows",
                       self.stage, self.dist, self.work, self.jre / "bin", self.case / "local-appdata"):
            folder.mkdir(parents=True, exist_ok=True)
        (self.jre / "bin/java.exe").write_bytes(b"fixture packaged runtime, never executed")
        shutil.copyfile(self.repo / "dev/release/run-windows-candidate.ps1", self.source / "dev/release/run-windows-candidate.ps1")
        (self.source / "dev/release/build-windows-package.ps1").write_text('''param([string]$Version,[string]$Channel,[string]$Distribution,[string]$JavaRuntime,[string]$CardPython,[string]$CardNode,[string]$OutputDir,[string]$WebView2Package)
$ErrorActionPreference = 'Stop'
[IO.File]::WriteAllText($env:REDUCTION_TOOLCHAIN_TEST_CAPTURE, (@{JavaRuntime=$JavaRuntime;Distribution=$Distribution} | ConvertTo-Json))
[IO.File]::WriteAllText((Join-Path $OutputDir ("Reduction-Windows-x64-v" + $Version + ".zip")), 'fixture archive')
''')
        (self.source / "dev/checks/platform/windows/windows-contracts.ps1").write_text('''param([string]$Package,[string]$EvidenceDir,[string]$Suite,[string]$JavaHome)
$ErrorActionPreference = 'Stop'
[IO.File]::WriteAllText((Join-Path $EvidenceDir ($Suite.ToLowerInvariant()+'.json')), (@{Suite=$Suite;JavaHome=$JavaHome;Package=$Package} | ConvertTo-Json))
''')
        self.env = {key: value for key, value in os.environ.items()
                    if not key.startswith("REDUCTION_WINDOWS_") and key != "JAVA_HOME"}
        self.env.update(REDUCTION_WINDOWS_POWERSHELL=str(self.ps),
            REDUCTION_WINDOWS_CHECKS="monolithic",
            REDUCTION_WINDOWS_JAVA_RUNTIME=str(self.jre), REDUCTION_WINDOWS_WORK_DIR=str(self.work),
            LOCALAPPDATA=windows.native(self.case / "local-appdata"),
            REDUCTION_TOOLCHAIN_TEST_CAPTURE=windows.native(self.capture),
            REDUCTION_TOOLCHAIN_TEST_VERSION_CALLS=windows.native(self.case / "version-calls.txt"))
        forwarded = ("LOCALAPPDATA", "JAVA_HOME", "REDUCTION_WINDOWS_JAVA_HOME", "REDUCTION_TOOLCHAIN_TEST_CAPTURE", "REDUCTION_TOOLCHAIN_TEST_VERSION_CALLS",
                     "REDUCTION_TOOLCHAIN_TEST_VERSION", "REDUCTION_TOOLCHAIN_TEST_EXTRACTED", "REDUCTION_TOOLCHAIN_TEST_MATRIX")
        self.env["WSLENV"] = ":".join([self.env.get("WSLENV", ""), *forwarded])

    def run_native(self):
        with patch.dict(os.environ, self.env, clear=True):
            windows.run_native(self.source, self.dist, self.stage, "1.2.3", "internal")

    def test_posix_jdk_is_forwarded_to_both_native_suites_without_replacing_jre(self):
        self.env["REDUCTION_WINDOWS_JAVA_HOME"] = str(self.jdk)
        self.run_native()
        self.assertEqual(json.loads(self.capture.read_text())["JavaRuntime"], windows.native(self.jre))
        for suite in ("package", "interactive"):
            self.assertEqual(json.loads((self.stage / (suite + ".json")).read_text())["JavaHome"], windows.native(self.jdk))
        self.assertEqual((self.case / "version-calls.txt").read_text(), "version-checked\n")
        self.assertFalse((self.jre / "bin/javac.exe").exists())

    def test_native_jdk_argument_and_jdk_runtime_fallback_are_supported(self):
        self.env["REDUCTION_WINDOWS_JAVA_HOME"] = windows.native(self.jdk)
        self.run_native()
        self.assertEqual(json.loads((self.stage / "package.json").read_text())["JavaHome"], windows.native(self.jdk))
        # A separate fresh invocation proves fallback only when the chosen runtime really has javac.
        for item in self.stage.iterdir():
            item.unlink()
        self.env.pop("REDUCTION_WINDOWS_JAVA_HOME")
        self.env["REDUCTION_WINDOWS_JAVA_RUNTIME"] = str(self.jdk)
        self.run_native()
        self.assertEqual(json.loads(self.capture.read_text())["JavaRuntime"], windows.native(self.jdk))
        self.assertEqual(json.loads((self.stage / "interactive.json").read_text())["JavaHome"], windows.native(self.jdk))

    def test_missing_compiler_fails_before_package_builder(self):
        with self.assertRaises(subprocess.CalledProcessError):
            self.run_native()
        self.assertFalse(self.capture.exists())
        self.assertEqual(list(self.stage.iterdir()), [])

    def test_direct_candidate_prefers_dedicated_jdk_environment(self):
        env = dict(self.env, REDUCTION_WINDOWS_JAVA_HOME=windows.native(self.jdk), JAVA_HOME=windows.native(self.jre))
        subprocess.run([str(self.ps), "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File",
            windows.native(self.source / "dev/release/run-windows-candidate.ps1"),
            "-Source", windows.native(self.source), "-Distribution", windows.native(self.dist),
            "-OutputDir", windows.native(self.stage), "-Version", "1.2.3", "-Channel", "internal",
            "-JavaRuntime", windows.native(self.jre), "-WorkDir", windows.native(self.work)],
            env=env, check=True, capture_output=True, text=True, errors="replace")
        self.assertEqual(json.loads((self.stage / "package.json").read_text())["JavaHome"], windows.native(self.jdk))

    def test_explicit_invalid_jdk_and_wrong_major_version_do_not_fall_back_or_package(self):
        self.env["JAVA_HOME"] = windows.native(self.jdk)
        self.env["REDUCTION_WINDOWS_JAVA_HOME"] = str(self.jre)
        with self.assertRaises(subprocess.CalledProcessError):
            self.run_native()
        self.assertFalse(self.capture.exists())
        self.env["REDUCTION_WINDOWS_JAVA_HOME"] = str(self.jdk)
        self.env["REDUCTION_TOOLCHAIN_TEST_VERSION"] = "javac 21.0.1"
        with self.assertRaises(subprocess.CalledProcessError):
            self.run_native()
        self.assertFalse(self.capture.exists())

    def test_windows_contracts_passes_explicit_jdk_to_actual_matrix_entry(self):
        checks = self.source / "dev/checks/platform/windows"
        shutil.copyfile(self.repo / "dev/checks/platform/windows/windows-contracts.ps1", checks / "windows-contracts.ps1")
        shutil.copyfile(self.repo / "dev/checks/platform/windows/checks.json", checks / "checks.json")
        extracted = self.case / "extracted"
        (extracted / "bundle").mkdir(parents=True)
        package = self.case / "candidate.zip"
        package.write_bytes(b"fixture extraction is supplied by package-input adapter")
        (checks / "package-input.ps1").write_text('''function Open-ContractPackage { param($Package,$Destination,$ExtractedPackage) return $env:REDUCTION_TOOLCHAIN_TEST_EXTRACTED }
''')
        (extracted / "bundle/windows-release.ps1").write_text('''function Read-ReleaseManifest { param($Bundle,[switch]$VerifyFiles) return @{releaseId='fixture';manifestSha256='fixture';sourceVersion='fixture'} }
''')
        matrix_capture = self.case / "matrix-arguments.json"
        (checks / "card-export-matrix.ps1").write_text('''param([string]$Bundle,[string]$EvidenceDir,[string]$JavaHome)
[IO.File]::WriteAllText($env:REDUCTION_TOOLCHAIN_TEST_MATRIX, (@{JavaHome=$JavaHome;Bundle=$Bundle} | ConvertTo-Json))
throw 'FIXTURE_MATRIX_REACHED'
''')
        env = dict(self.env, REDUCTION_TOOLCHAIN_TEST_EXTRACTED=windows.native(extracted),
                   REDUCTION_TOOLCHAIN_TEST_MATRIX=windows.native(matrix_capture))
        result = subprocess.run([str(self.ps), "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File",
            windows.native(checks / "windows-contracts.ps1"), "-Package", windows.native(package),
            "-EvidenceDir", windows.native(self.stage), "-Suite", "Package", "-JavaHome", windows.native(self.jdk)],
            env=env, capture_output=True, text=True, errors="replace")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("FIXTURE_MATRIX_REACHED", result.stdout + result.stderr)
        self.assertEqual(json.loads(matrix_capture.read_text())["JavaHome"], windows.native(self.jdk))


class WindowsCandidateDriverTest(unittest.TestCase):
    def test_build_only_skips_windows_checks_when_they_are_deferred(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            source, distribution, stage = root / "source", root / "distribution", root / "stage"
            for folder in (source, distribution, stage):
                folder.mkdir()
            powershell = root / "powershell.exe"
            powershell.write_bytes(b"fixture")
            commands = []

            def fake_run(command, **kwargs):
                commands.append(command)
                (stage / "Reduction-Windows-x64-v1.2.3.zip").write_bytes(b"fixture zip")
                (stage / "windows-build.json").write_text(json.dumps(
                    {"schema": 1, "archive": "Reduction-Windows-x64-v1.2.3.zip", "javaHome": r"C:\\Windows JDK"}),
                    encoding="utf-8")
                return subprocess.CompletedProcess(command, 0)

            with patch.dict(os.environ, {"REDUCTION_WINDOWS_POWERSHELL": str(powershell)}, clear=True), \
                    patch.object(windows, "load_requirements", return_value={"REDUCTION_POWERSHELL": str(powershell)}), \
                    patch.object(windows, "native", side_effect=str), \
                    patch.object(windows.subprocess, "run", side_effect=fake_run), \
                    patch("windows_checks.run", side_effect=AssertionError("checks must be deferred")):
                windows.run_native(source, distribution, stage, "1.2.3", "internal", checks=False)

            self.assertEqual(commands[0][-1], "-BuildOnly")
            self.assertEqual(len(commands), 1)
            self.assertTrue((stage / "Reduction-Windows-x64-v1.2.3.zip").is_file())

    def test_default_path_builds_only_then_runs_independent_checks(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            source, distribution, stage = root / "source", root / "distribution", root / "stage"
            for folder in (source, distribution, stage):
                folder.mkdir()
            powershell = root / "powershell.exe"
            powershell.write_bytes(b"fixture")
            commands = []
            called = {}

            def fake_run(command, **kwargs):
                commands.append(command)
                (stage / "Reduction-Windows-x64-v1.2.3.zip").write_bytes(b"fixture zip")
                (stage / "windows-build.json").write_text(json.dumps(
                    {"schema": 1, "archive": "Reduction-Windows-x64-v1.2.3.zip", "javaHome": r"C:\\Windows JDK"}),
                    encoding="utf-8")
                return subprocess.CompletedProcess(command, 0)

            def fake_checks(package, source_arg, **kwargs):
                called["checks"] = (package, source_arg, kwargs)
                return []

            def fake_suites(package, source_arg, **kwargs):
                called["suites"] = (package, source_arg, kwargs)

            with patch.dict(os.environ, {"REDUCTION_WINDOWS_POWERSHELL": str(powershell)}, clear=True), \
                    patch.object(windows, "load_requirements", return_value={"REDUCTION_POWERSHELL": str(powershell)}), \
                    patch.object(windows, "native", side_effect=str), \
                    patch.object(windows.subprocess, "run", side_effect=fake_run), \
                    patch("windows_checks.run", side_effect=fake_checks), \
                    patch("windows_checks.suite_receipts", side_effect=fake_suites):
                windows.run_native(source, distribution, stage, "1.2.3", "internal")

            self.assertEqual(commands[0][-1], "-BuildOnly")
            self.assertEqual(called["checks"][0], stage / "Reduction-Windows-x64-v1.2.3.zip")
            self.assertEqual(called["checks"][2]["java_home"], r"C:\\Windows JDK")
            self.assertEqual(called["suites"][0], called["checks"][0])


if __name__ == "__main__":
    unittest.main()
