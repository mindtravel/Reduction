import base64
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest
from unittest.mock import patch
from zipfile import ZipFile, ZipInfo

import installed_http_check as httpcheck
import internal_build as builder
import run_release_gate
import source_archive
from source_archive import inventory, unpack_source, write_ci_inputs, write_source_archive


PNG = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAFklEQVR4nGMUibrDwMDAxMDAwMDAAAAO2gFO12e/OwAAAABJRU5ErkJggg==")


def quick_ui_fixture(schema=3):
    historical = ("web-contracts", "themed-controls", "phone-connection", "mika-settings", "design", "accessibility")
    matrices = {
        1: historical,
        2: (*historical, "chat-composer"),
        3: ("preview", "web-contracts", "themed-controls", "phone-connection", "chat-composer", "question-inbox",
            "shared-model-settings", "mika-settings", "design", "accessibility", "pet-reply"),
    }
    matrices[4] = (*matrices[3], "card-directory")
    matrices[5] = (*matrices[4], "card-directory-workspaces")
    matrices[6] = (*matrices[5], "dividers")
    matrices[7] = tuple(name for name in matrices[6] if name != "question-inbox")
    matrices[8] = (*matrices[7], "card-render-performance")
    return {"schema": schema, "mode": "quick", "status": "passed",
            "stages": [{"id": name, "status": "passed"} for name in matrices[schema]]}


def http_frontend_fixture(jar_sha, assets):
    return {
        "schema": 3, "status": "passed", "negativeControl": None, "desktopJarSha256": jar_sha,
        "assetManifestSha256": httpcheck.manifest_digest(assets),
        "scenarios": [{
            "id": "installed-http", "status": "passed",
            "steps": [{"label": "fixture http check", "status": "passed"}],
            "assets": assets, "assetManifestSha256": httpcheck.manifest_digest(assets),
            "settings": {"autoSpeakBefore": True, "autoSpeakAfter": False, "saved": True},
            "card": {"cardId": "fixture-card", "createdStatus": "created", "savedStatus": "saved",
                     "path": "regression/path-sample", "resolvedId": "fixture-card", "listed": True,
                     "seededText": "first body", "editedText": "edited body",
                     "documentSha256": "a" * 64, "editedDocumentSha256": "b" * 64},
            "history": {"before": [], "after": [], "reload": [], "ids": []},
            "reload": {"indexSha256": assets["index.html"], "historySame": True},
            "host": {"pid": 4321, "ready": True},
            "shutdown": {"pid": 4321, "state": "gone"},
        }],
    }


def write_http_evidence(snapshot, distribution, evidence):
    manifest, jar_sha = httpcheck.write_manifest(snapshot, distribution, evidence)
    (evidence / "report.json").write_text(json.dumps(http_frontend_fixture(jar_sha, manifest["assets"])))
    return jar_sha


def frontend_fixture(jar_sha, schema=1):
    scenarios = []
    for name in ["desktop-mouse", "narrow-touch"]:
        scenarios.append({"id": name, "status": "passed", "steps": [{"label": "fixture check", "status": "passed"}],
                          "screenshots": [name + ".png"], "card": {"cardId": "fixture-" + name,
                          "documentSha256": "b" * 64, "seededText": name, "visibleText": {"text": name, "topHit": "IFRAME"}}})
    if schema == 2:
        for scene in scenarios:
            name = scene["id"]
            chat = {"prompt": "Hello", "reply": "Received", "modelRequests": 1, "bridgeSubmissions": 1}
            for key in ("historyBeforeReload", "historyAfterReload", "visibleAfterReload"):
                chat[key] = [{"id": "1", "role": "user", "content": "Hello"},
                             {"id": "2", "role": "assistant", "content": "Received"}]
            scene.update(chat=chat, screenshots=[name + "-restored.png", name + "-chat.png"])
    return {"schema": schema, "status": "passed", "desktopJarSha256": jar_sha, "negativeControl": None, "scenarios": scenarios}


class InternalBuildEnvironmentTest(unittest.TestCase):
    def test_workspace_scope_can_find_user_bus_without_inheriting_credentials(self):
        with patch.dict(os.environ, {
            "XDG_RUNTIME_DIR": "/run/user/1000",
            "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1000/bus",
            "DEEPSEEK_API_KEY": "fixture",
            "REDUCTION_DATA_DIR": "/personal",
        }, clear=True):
            env = builder.build_environment(Path("/candidate/work"), Path("/candidate"))
        self.assertEqual(env["XDG_RUNTIME_DIR"], "/run/user/1000")
        self.assertEqual(env["DBUS_SESSION_BUS_ADDRESS"], "unix:path=/run/user/1000/bus")
        self.assertEqual(env["REDUCTION_DATA_DIR"], "/candidate/work/data")
        self.assertNotIn("DEEPSEEK_API_KEY", env)


class FrontendReportTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.evidence = self.root / "evidence"
        self.evidence.mkdir()
        self.jar = self.root / "desktop.jar"
        self.jar.write_bytes(b"fixture JAR")
        self.jar_sha = builder.sha(self.jar)
        self.report = self.evidence / "report.json"
        for scenario in frontend_fixture(self.jar_sha)["scenarios"]:
            (self.evidence / scenario["screenshots"][0]).write_bytes(PNG)

    def test_quick_report_requires_the_complete_passing_matrix(self):
        passing = quick_ui_fixture()
        self.report.write_text(json.dumps(passing))
        self.assertEqual(builder.verify_quick_report(self.evidence), builder.sha(self.report))
        stages = passing["stages"]
        for override in [
            {"schema": True}, {"mode": "full"}, {"status": "running"}, {"status": "failed"},
            {"stages": stages[1:]}, {"stages": stages + stages[:1]},
            {"stages": stages[:-1] + stages[:1]}, {"stages": stages[:-1] + [{"id":"unknown","status":"passed"}]},
            {"stages": stages[:-1] + [{**stages[-1], "status":"failed"}]}
        ]:
            with self.subTest(override=override):
                self.report.write_text(json.dumps({**passing, **override}))
                with self.assertRaises(ValueError):
                    builder.verify_quick_report(self.evidence)
        real = self.root / "old-report.json"
        real.write_text(json.dumps(passing))
        self.report.unlink()
        self.report.symlink_to(real)
        with self.assertRaisesRegex(ValueError, "Missing or linked quick UI report"):
            builder.verify_quick_report(self.evidence)

    def test_sealed_quick_reports_use_only_their_original_schema_matrices(self):
        for schema in (1, 2):
            with self.subTest(schema=schema):
                report = quick_ui_fixture(schema)
                raw = json.dumps(report, indent=2).encode()
                self.report.write_bytes(raw)
                self.assertEqual(builder.verify_quick_report(self.evidence, allow_legacy=True), builder.sha(self.report))
                self.assertEqual(raw, self.report.read_bytes())  # Reading an archive never rewrites its report.
                with self.assertRaises(ValueError):
                    builder.verify_quick_report(self.evidence)
                stages = report["stages"]
                for change in [
                    {"stages": stages[1:]},
                    {"stages": stages + stages[:1]},
                    {"stages": stages[:-1] + stages[:1]},
                    {"stages": stages[:-1] + [{"id": "unknown", "status": "passed"}]},
                    {"stages": stages[:-1] + [{**stages[-1], "status": "failed"}]},
                    {"stages": stages + [{"id": "shared-model-settings", "status": "passed"}]},
                ]:
                    with self.subTest(change=change):
                        self.report.write_text(json.dumps({**report, **change}))
                        with self.assertRaises(ValueError):
                            builder.verify_quick_report(self.evidence, allow_legacy=True)
        self.report.write_text(json.dumps(quick_ui_fixture()))
        with self.assertRaises(ValueError):
            builder.verify_quick_report(self.evidence, allow_legacy=True)

    def test_schema_seven_is_schema_six_without_the_question_inbox(self):
        # The question inbox left with the two-layer chain. A report may not keep that stage under
        # the new number, nor drop it under the old one.
        current = quick_ui_fixture(7)
        self.assertNotIn("question-inbox", [row["id"] for row in current["stages"]])
        self.report.write_text(json.dumps(current))
        self.assertEqual(builder.sha(self.report), builder.verify_quick_report(self.evidence))
        self.report.write_text(json.dumps({**quick_ui_fixture(6), "schema": 7}))
        with self.assertRaisesRegex(ValueError, "all required passing stages"):
            builder.verify_quick_report(self.evidence)
        self.report.write_text(json.dumps({**current, "schema": 6}))
        with self.assertRaisesRegex(ValueError, "all required passing stages"):
            builder.verify_quick_report(self.evidence)

    def test_each_later_schema_requires_exactly_the_stage_it_added(self):
        # A report cannot claim a newer schema while leaving out the stage that schema introduced,
        # nor carry that stage under an older schema number.
        for schema, added in ((4, "card-directory"), (5, "card-directory-workspaces"), (6, "dividers"),
                              (8, "card-render-performance")):
            with self.subTest(schema=schema):
                complete = quick_ui_fixture(schema)
                self.report.write_text(json.dumps(complete))
                self.assertEqual(builder.sha(self.report), builder.verify_quick_report(self.evidence))
                missing = {**complete, "stages": [row for row in complete["stages"] if row["id"] != added]}
                self.report.write_text(json.dumps(missing))
                with self.assertRaisesRegex(ValueError, "all required passing stages"):
                    builder.verify_quick_report(self.evidence)
                self.report.write_text(json.dumps({**complete, "schema": schema - 1}))
                with self.assertRaisesRegex(ValueError, "all required passing stages"):
                    builder.verify_quick_report(self.evidence)

    def test_current_schema_requires_every_current_stage_and_rejects_a_retired_or_downgraded_matrix(self):
        current = quick_ui_fixture()
        for stage in current["stages"]:
            for mutation in ("missing", "failed", "duplicate"):
                with self.subTest(stage=stage["id"], mutation=mutation):
                    report = json.loads(json.dumps(current))
                    if mutation == "missing":
                        report["stages"] = [row for row in report["stages"] if row["id"] != stage["id"]]
                    elif mutation == "failed":
                        next(row for row in report["stages"] if row["id"] == stage["id"])["status"] = "failed"
                    else:
                        report["stages"].append(stage)
                    self.report.write_text(json.dumps(report))
                    with self.assertRaises(ValueError):
                        builder.verify_quick_report(self.evidence)
        for schema in (1, 2):
            report = {**quick_ui_fixture(schema), "schema": 3}
            self.report.write_text(json.dumps(report))
            with self.assertRaises(ValueError):
                builder.verify_quick_report(self.evidence)
        report = json.loads(json.dumps(current))
        next(row for row in report["stages"] if row["id"] == "shared-model-settings")["id"] = "remote-chief-settings"
        self.report.write_text(json.dumps(report))
        with self.assertRaises(ValueError):
            builder.verify_quick_report(self.evidence)
        for invalid in (True, "3", 3.0, 0, 4, None):
            self.report.write_text(json.dumps({**current, "schema": invalid}))
            with self.assertRaises(ValueError):
                builder.verify_quick_report(self.evidence)
        # Historical producers did not promise a stage order; strict membership and uniqueness remain sufficient.
        self.report.write_text(json.dumps({**current, "stages": list(reversed(current["stages"]))}))
        self.assertEqual(builder.sha(self.report), builder.verify_quick_report(self.evidence))

    def sealed_quick_fixture(self, candidate_schema, report_schema):
        identity = hashlib.sha256(f"sealed-{candidate_schema}-{report_schema}".encode()).hexdigest()
        folder = self.root / "internal" / identity
        folder.mkdir(parents=True)
        entry = {"candidate": identity, "verificationSchema": candidate_schema, "desktopJarSha256": self.jar_sha}
        for kind, name in (("android", "archived.apk"), ("windows", "archived.zip")):
            (folder / name).write_bytes(("unchanged " + kind).encode())
            entry[kind] = {"name": name, "sha256": builder.sha(folder / name)}
        for name, field in (("source.tar", "sourceTarSha256"), ("windows-receipt.json", "windowsReceiptSha256")):
            (folder / name).write_bytes(("unchanged " + name).encode())
            entry[field] = builder.sha(folder / name)
        evidence = folder.parent / "frontend-evidence" / identity / "archived-attempt" / "journey"
        evidence.mkdir(parents=True)
        journey = frontend_fixture(self.jar_sha)
        for scene in journey["scenarios"]:
            (evidence / scene["screenshots"][0]).write_bytes(PNG)
        (evidence / "report.json").write_text(json.dumps(journey))
        entry["frontendEvidence"] = evidence.relative_to(folder.parent).as_posix()
        entry["frontendReportSha256"] = builder.sha(evidence / "report.json")
        quick = evidence.with_name("ui-regression")
        quick.mkdir()
        (quick / "report.json").write_text(json.dumps(quick_ui_fixture(report_schema), indent=2))
        entry["uiRegressionEvidence"] = quick.relative_to(folder.parent).as_posix()
        entry["uiRegressionReportSha256"] = builder.sha(quick / "report.json")
        return folder, entry, quick / "report.json"

    def test_stored_candidate_schema_binds_the_report_generation_without_rewriting_history(self):
        for report_schema in (1, 2):
            with self.subTest(historical_report=report_schema):
                folder, entry, report = self.sealed_quick_fixture(2, report_schema)
                raw = report.read_bytes()
                report.chmod(0o400)
                builder.verify_stored(folder, entry)
                self.assertEqual(raw, report.read_bytes())
                self.assertEqual(0o400, report.stat().st_mode & 0o777)
                with self.assertRaises(ValueError):
                    builder.verify_stored(folder, {**entry, "verificationSchema": 3})
                # Work only on the isolated fixture when checking cross-generation substitution.
                report.chmod(0o600)
                report.write_text(json.dumps(quick_ui_fixture()))
                with self.assertRaises(ValueError):
                    builder.verify_stored(folder, {**entry, "uiRegressionReportSha256": builder.sha(report)})
        folder, entry, report = self.sealed_quick_fixture(3, 3)
        builder.verify_stored(folder, entry)
        with self.assertRaises(ValueError):
            builder.verify_stored(folder, {**entry, "verificationSchema": 2})
        for old in (1, 2):
            report.write_text(json.dumps(quick_ui_fixture(old)))
            with self.assertRaises(ValueError):
                builder.verify_stored(folder, {**entry, "uiRegressionReportSha256": builder.sha(report)})
        for invalid in (True, 0, 4, None):
            with self.assertRaisesRegex(ValueError, "Unknown internal candidate verification schema"):
                builder.verify_stored(folder, {**entry, "verificationSchema": invalid})

    def test_cli_accepts_additional_green_steps_and_rejects_empty_scenarios(self):
        report = frontend_fixture(self.jar_sha)
        report["scenarios"][0]["steps"].extend([{"label": "read back", "status": "passed"}] * 3)
        self.report.write_text(json.dumps(report))
        command = [sys.executable, "-B", str(Path(builder.__file__).with_name("verify_frontend_report.py")),
                   "--evidence", str(self.evidence), "--jar", str(self.jar)]
        self.assertEqual(subprocess.check_output(command, text=True).strip(), builder.sha(self.report))
        report["scenarios"] = []
        self.report.write_text(json.dumps(report))
        rejected = subprocess.run(command, capture_output=True, text=True)
        self.assertNotEqual(0, rejected.returncode)
        self.assertIn("Missing desktop-mouse or narrow-touch", rejected.stderr)

    def test_current_report_requires_single_send_and_both_chat_readbacks(self):
        def verify(report):
            self.report.write_text(json.dumps(report))
            return builder.verify_frontend_report(self.evidence, self.jar_sha, require_chat=True)

        current = frontend_fixture(self.jar_sha, 2)
        for scene in current["scenarios"]:
            for image in scene["screenshots"]:
                (self.evidence / image).write_bytes(PNG)
        self.assertEqual(verify(current), builder.sha(self.report))
        with self.assertRaisesRegex(ValueError, "schema 2"):
            verify(frontend_fixture(self.jar_sha))
        for field, value in [("bridgeSubmissions", 2), ("modelRequests", True), ("prompt", "different"),
                             ("reply", ""), ("historyBeforeReload", []), ("historyAfterReload", []),
                             ("visibleAfterReload", [])]:
            with self.subTest(field=field):
                bad = frontend_fixture(self.jar_sha, 2)
                bad["scenarios"][0]["chat"][field] = value
                with self.assertRaises(ValueError):
                    verify(bad)
        current["scenarios"][1]["screenshots"].pop()
        with self.assertRaisesRegex(ValueError, "screenshot"):
            verify(current)

    def test_browserless_report_binds_assets_history_and_the_stopped_host(self):
        assets = {name: hashlib.sha256(name.encode()).hexdigest() for name in httpcheck.ASSETS}
        manifest = {"schema": 1, "assets": assets, "assetManifestSha256": httpcheck.manifest_digest(assets),
                    "desktopJarSha256": self.jar_sha}
        (self.evidence / "asset-manifest.json").write_text(json.dumps(manifest))
        current = http_frontend_fixture(self.jar_sha, assets)
        self.report.write_text(json.dumps(current))
        self.assertEqual(builder.verify_frontend_report(self.evidence, self.jar_sha, require_schema=3),
                         builder.sha(self.report))
        command = [sys.executable, "-B", str(Path(builder.__file__).with_name("verify_frontend_report.py")),
                   "--require-schema", "3", "--evidence", str(self.evidence), "--jar", str(self.jar)]
        self.assertEqual(subprocess.check_output(command, text=True).strip(), builder.sha(self.report))
        for location, value in [
            (("scenarios", 0, "id"), "desktop-mouse"),
            (("scenarios", 0, "card", "savedStatus"), "created"),
            (("scenarios", 0, "card", "resolvedId"), "another-card"),
            (("scenarios", 0, "card", "editedDocumentSha256"), "a" * 64),
            (("scenarios", 0, "history", "after"), [{"id": "1", "role": "user", "content": "x"}]),
            (("scenarios", 0, "reload", "historySame"), False),
            (("scenarios", 0, "reload", "indexSha256"), "0" * 64),
            (("scenarios", 0, "shutdown", "state"), "alive"),
            (("assetManifestSha256",), "0" * 64),
        ]:
            with self.subTest(location=location):
                result = json.loads(json.dumps(current))
                item = result
                for key in location[:-1]:
                    item = item[key]
                item[location[-1]] = value
                self.report.write_text(json.dumps(result))
                with self.assertRaises(ValueError):
                    builder.verify_frontend_report(self.evidence, self.jar_sha, require_schema=3)
        self.report.write_text(json.dumps(frontend_fixture(self.jar_sha, 2)))
        with self.assertRaisesRegex(ValueError, "schema 3"):
            builder.verify_frontend_report(self.evidence, self.jar_sha, require_schema=3)

    def test_rejects_incomplete_results_and_cross_batch_evidence(self):
        for location, value in [
            (("negativeControl",), "reject-move"), (("scenarios",), []),
            (("scenarios", 1, "id"), "desktop-mouse"), (("scenarios", 1, "id"), "other"),
            (("scenarios", 1, "status"), "failed"), (("scenarios", 1, "steps"), []),
            (("scenarios", 0, "steps", 0, "status"), "running"), (("scenarios", 0, "steps", 0, "label"), ""),
            (("scenarios", 0, "card", "cardId"), " "), (("scenarios", 1, "card", "documentSha256"), "abc"),
            (("scenarios", 0, "card", "visibleText"), None), (("scenarios", 0, "card", "visibleText", "text"), "other"),
            (("scenarios", 0, "card", "visibleText", "topHit"), "DIV"), (("scenarios", 1, "screenshots"), []),
            (("scenarios", 0, "screenshots"), ["../outside.png"]), (("scenarios", 0, "screenshots"), ["missing.png"]),
            (("scenarios", 1, "screenshots"), ["desktop-mouse.png"]), (("scenarios", 1, "errors"), ["pageerror"])
        ]:
            with self.subTest(location=location, value=value):
                result = frontend_fixture(self.jar_sha)
                item = result
                for key in location[:-1]:
                    item = item[key]
                item[location[-1]] = value
                self.report.write_text(json.dumps(result))
                with self.assertRaises(ValueError):
                    builder.verify_frontend_report(self.evidence, self.jar_sha)
        result = frontend_fixture(self.jar_sha)
        del result["negativeControl"]
        self.report.write_text(json.dumps(result))
        with self.assertRaisesRegex(ValueError, "negativeControl"):
            builder.verify_frontend_report(self.evidence, self.jar_sha)

    def test_png_contents_and_links_are_verified(self):
        self.report.write_text(json.dumps(frontend_fixture(self.jar_sha)))
        screenshot = self.evidence / "desktop-mouse.png"
        for invalid in (b"fixture image", PNG[:24], PNG[:-12], PNG[:33] + PNG[-12:],
                        PNG[:-5] + b"X" + PNG[-4:], PNG + b"extra"):
            with self.subTest(size=len(invalid)):
                screenshot.write_bytes(invalid)
                with self.assertRaisesRegex(ValueError, "Invalid PNG"):
                    builder.verify_frontend_report(self.evidence, self.jar_sha)
        outside = self.root / "outside.png"
        outside.write_bytes(PNG)
        screenshot.unlink()
        screenshot.symlink_to(outside)
        with self.assertRaisesRegex(ValueError, "linked frontend evidence"):
            builder.verify_frontend_report(self.evidence, self.jar_sha)
        copied = self.root / "other-report.json"
        self.report.rename(copied)
        self.report.symlink_to(copied)
        with self.assertRaisesRegex(ValueError, "linked frontend evidence.*report.json"):
            builder.verify_frontend_report(self.evidence, self.jar_sha)


class FrontendPlatformTest(unittest.TestCase):
    def test_the_windows_desktop_host_requires_a_runnable_windows_java(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            runnable = root / "java"
            runnable.write_text("#!/bin/sh\nexit 0\n")
            runnable.chmod(0o755)
            broken = root / "broken-java"
            broken.write_text("#!/bin/sh\nexit 1\n")
            broken.chmod(0o755)
            self.assertEqual(builder.FRONTEND_PLATFORM_NOT_RUN, builder.frontend_platform_reason({}))
            self.assertEqual(builder.FRONTEND_PLATFORM_NOT_RUN,
                             builder.frontend_platform_reason({"REDUCTION_WINDOWS_JAVA": ""}))
            self.assertEqual(builder.FRONTEND_PLATFORM_NOT_RUN,
                             builder.frontend_platform_reason({"REDUCTION_WINDOWS_JAVA": str(root / "missing")}))
            self.assertEqual(builder.FRONTEND_PLATFORM_NOT_RUN,
                             builder.frontend_platform_reason({"REDUCTION_WINDOWS_JAVA": str(broken)}))
            self.assertIsNone(builder.frontend_platform_reason({"REDUCTION_WINDOWS_JAVA": str(runnable)}))
            home = root / "jdk"
            (home / "bin").mkdir(parents=True)
            (home / "bin/java.exe").write_text(runnable.read_text())
            (home / "bin/java.exe").chmod(0o755)
            self.assertIsNone(builder.frontend_platform_reason({"REDUCTION_WINDOWS_JAVA_HOME": str(home)}))

    def test_a_missing_windows_java_is_recorded_before_any_npm_command_runs(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            evidence = root / "attempt" / "journey"
            evidence.mkdir(parents=True)
            distribution = root / "distribution"
            (distribution / "lib").mkdir(parents=True)
            (distribution / "lib/desktop.jar").write_bytes(b"frozen jar")
            with patch.object(builder.subprocess, "run", side_effect=AssertionError("npm must not run")):
                with self.assertRaises(builder.FrontendNotRun) as raised:
                    builder.verify_frontend(root, distribution, evidence, {"REDUCTION_WINDOWS_JAVA": ""})
            receipt = raised.exception.receipt
            self.assertEqual(root / "attempt" / "frontend-platform.json", receipt)
            self.assertEqual("not-run", json.loads(receipt.read_text())["status"])
            self.assertFalse((evidence / "report.json").exists())


class ReleaseGateFrontendTest(unittest.TestCase):
    def test_the_gate_runs_the_shared_http_check_under_the_windows_java(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            java = root / "java"
            java.write_text("#!/bin/sh\nexit 0\n")
            java.chmod(0o755)
            calls, checks = [], []

            def fake_run(command, **kwargs):
                calls.append((list(command), kwargs.get("env", {})))
                return subprocess.CompletedProcess(command, 0)

            def fake_http(source, distribution, evidence, selected_java, **kwargs):
                checks.append((source, distribution, evidence, selected_java, kwargs.get("env", {})))

            with patch.dict(os.environ, {"REDUCTION_WINDOWS_JAVA": str(java)}, clear=True), \
                    patch.object(run_release_gate.installed_http_check, "run", side_effect=fake_http), \
                    patch("run_release_gate.subprocess.run", side_effect=fake_run):
                status = run_release_gate.frontend(
                    root, Path("platform/windows/build/install/reduction"), root / "frontend", False)
            self.assertEqual(0, status)
            self.assertEqual(1, len(checks))
            source, distribution, evidence, selected_java, env = checks[0]
            self.assertEqual(root, source)
            self.assertEqual((root / "platform/windows/build/install/reduction").resolve(), distribution)
            self.assertEqual(root / "frontend", evidence)
            self.assertEqual(str(java), selected_java)
            self.assertEqual(str(java), env["REDUCTION_TEST_JAVA"])
            self.assertEqual(str(java), env["REDUCTION_WINDOWS_JAVA"])
            verify = [command for command, _ in calls if "--require-schema" in command]
            self.assertEqual(1, len(verify))
            self.assertEqual("3", verify[0][verify[0].index("--require-schema") + 1])


class InternalBuildTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.repo = self.root/"repo"
        self.repo.mkdir()
        self.state = self.root/"state"
        self.git("init", "-b", "main")
        for name, data in {
            "device/android/build.gradle.kts": "fixture",
            "settings.gradle.kts": "fixture\n",
            "version.properties": "versionName=1.2.3\nversionCode=73\n",
            "shared/application/src/main/A.kt": "before\n",
            ".gitignore": "ignored.kt\nbuild/\n!/dev/checks/dev/build/\nnode_modules/\nlocal.env\nkeystore.properties\n/.local/\n"
                          "screenshots/\nevidence/\n/dev/verification/\n",
        }.items():
            self.write(name, data)
        self.git("add", ".")
        self.git("-c", "user.name=fixture", "-c", "user.email=fixture@localhost",
                 "-c", "commit.gpgSign=false", "commit", "-m", "baseline")
        env = patch.dict(os.environ, {"REDUCTION_INTERNAL_BRANCH":"main"})
        env.start()
        self.addCleanup(env.stop)

    def git(self, *args):
        return subprocess.run(["git", *args], cwd=self.repo, check=True, capture_output=True)

    def write(self, path, content):
        f = self.repo/path
        f.parent.mkdir(parents=True, exist_ok=True)
        f.write_bytes(content.encode())

    def test_freeze_captures_worktree_bytes_without_ignored_files_or_links(self):
        self.write("shared/application/src/main/A.kt", "dirty\r\n")
        self.write("device/android/src/main/New.kt", "new\n")
        for path in ["device/android/src/main/ignored.kt", "device/android/build/report.kt",
                     "local.env", "keystore.properties", ".local/share/reduction/profile.json",
                     "dev/checks/node_modules/module/index.js", "dev/checks/shared/web/screenshots/old.png",
                     "dev/checks/device/windows/evidence/report.json",
                     "dev/verification/artifacts/user.json"]:
            self.write(path, "local only")
        self.write("plugin/core/prompt-resources.gradle.kts", "compiled resource recipe")
        plugin_files = ["plugin/tool/mika/build.gradle.kts", "plugin/tool/mika/src/main/kotlin/Mika.kt",
                        "plugin/tool/mika/src/main/resources/META-INF/services/com.mindtravel.reduction.runtime.loading.tool.ChatToolProvider"]
        for name in plugin_files:
            self.write(name, "frozen plugin input")
        frontend_files = ["dev/checks/package.json", "dev/checks/package-lock.json",
                          "dev/checks/shared/web/design-baselines/narrow-classic-send-control.png",
                          "dev/checks/support/browser/read-asset.mjs", "dev/checks/integration/frontend-journey.mjs",
                          "dev/checks/dev/build/skin-catalog.test.mjs", "shared/web/contracts/bridge-contract.ts"]
        for name in frontend_files:
            self.write(name, "frozen frontend input")
        self.git("add", "-f", "local.env")  # Forcing an ignored file into the index does not make it source.
        src = self.root/"snapshot"
        records = inventory(self.repo)
        archive = self.root/"source.tar"
        write_source_archive(self.repo, archive, records)
        src.mkdir()
        unpack_source(archive, src, builder.sha(archive))
        with tarfile.open(archive) as t:
            self.assertTrue(all(m.isfile() for m in t))
            self.assertEqual(set(records), set(t.getnames()))
            self.assertIn("plugin/core/prompt-resources.gradle.kts", t.getnames())
            self.assertTrue(set(plugin_files).issubset(t.getnames()))
            self.assertTrue(set(frontend_files).issubset(t.getnames()))
            self.assertEqual(b"dirty\r\n", t.extractfile("shared/application/src/main/A.kt").read())
            self.assertEqual(b"new\n", t.extractfile("device/android/src/main/New.kt").read())
            self.assertFalse(any("local only" in t.extractfile(n).read().decode() for n in t.getnames()))
        self.write("device/android/src/main/New.kt", "after")
        self.assertEqual(b"dirty\r\n", (src/"shared/application/src/main/A.kt").read_bytes())
        self.assertEqual(b"new\n", (src/"device/android/src/main/New.kt").read_bytes())
        with self.assertRaisesRegex(ValueError, "changed while freezing"):
            write_source_archive(self.repo, self.root/"other.tar", records)
        (self.repo/"device/android/src/main/New.kt").unlink()
        (self.repo/"device/android/src/main/New.kt").symlink_to(self.repo/"local.env")
        with self.assertRaises((OSError, ValueError)):
            inventory(self.repo)

    def test_worktree_identity_records_head_and_the_dirty_digest(self):
        head = self.git("rev-parse", "HEAD").stdout.decode().strip()
        clean = source_archive.worktree_identity(self.repo)
        self.assertEqual(clean["head"], head)
        self.write("shared/application/src/main/A.kt", "dirty\r\n")
        dirty = source_archive.worktree_identity(self.repo)
        self.assertEqual(dirty["head"], head)
        self.assertNotEqual(clean["dirty"], dirty["dirty"])

    def test_snapshot_rejects_a_commit_landing_during_capture(self):
        records = inventory(self.repo)
        real_inventory = source_archive.inventory

        def inventory_then_commit(repo):
            value = real_inventory(repo)
            self.git("-c", "user.name=fixture", "-c", "user.email=fixture@localhost",
                     "-c", "commit.gpgSign=false", "commit", "--allow-empty", "-m", "raced")
            return value

        with patch("source_archive.inventory", side_effect=inventory_then_commit):
            with self.assertRaisesRegex(ValueError, "changed during capture"):
                write_source_archive(self.repo, self.root/"raced.tar", records)
        self.assertFalse((self.root/"raced.tar").exists())

    def test_snapshot_rejects_a_dirty_change_and_names_the_file(self):
        records = inventory(self.repo)
        real_inventory = source_archive.inventory

        def inventory_then_edit(repo):
            value = real_inventory(repo)
            self.write("shared/application/src/main/A.kt", "raced\r\n")
            return value

        with patch("source_archive.inventory", side_effect=inventory_then_edit):
            with self.assertRaisesRegex(ValueError, r"changed during capture.*A\.kt"):
                write_source_archive(self.repo, self.root/"raced-dirty.tar", records)
        self.assertFalse((self.root/"raced-dirty.tar").exists())

    def test_only_configured_local_branch_builds(self):
        self.git("checkout", "-b", "other")
        with self.assertRaisesRegex(ValueError, "trusted local"):
            builder.build_internal(self.repo, self.state)
        self.assertFalse(self.state.exists())
        with patch.dict(os.environ, {"REDUCTION_INTERNAL_BRANCH":"other"}):
            self.assertEqual("other", builder.trusted_branch(self.repo))

    def fake_gradle(self, snapshot, version, code, env, log, **kwargs):
        names = ("device/android/build.gradle.kts", "version.properties")
        manifest = "\n".join(builder.sha(snapshot/n)+"  "+n for n in names).encode()
        fingerprint = hashlib.sha256(manifest).hexdigest()
        for relative in ("device/android/build/outputs/apk/internal/app-internal.apk", "device/windows/build/install/reduction/lib/desktop.jar"):
            target = snapshot/relative
            target.parent.mkdir(parents=True, exist_ok=True)
            with ZipFile(target, "w") as z:
                z.writestr("reduction-source-manifest.txt", manifest)
                z.writestr("reduction-source-version.txt", fingerprint)
        self.assertNotIn("REDUCTION_UPDATE_HOST", env)
        self.assertNotIn("REDUCTION_ANDROID_KEYSTORE_PROPERTIES", env)
        self.assertNotEqual(env["REDUCTION_DATA_DIR"], str(self.repo))

    def fake_windows(self, source, dist, out, version, channel, *, source_version):
        jar = dist/"lib/desktop.jar"
        package = out/"fixture.zip"
        release_id = version + "-" + "a"*32
        manifest = dict(schema=2, releaseId=release_id, sourceVersion=source_version,
                        channel=channel, files={"lib/desktop.jar":builder.sha(jar)})
        with ZipFile(package, "w") as z:
            z.write(jar, "bundle/lib/desktop.jar")
            z.writestr("bundle/release-id.txt", release_id)
            z.writestr("bundle/release-manifest.json", json.dumps(manifest))
        (out/"windows-receipt.json").write_text(json.dumps({"sourceVersion":source_version}))
        return package

    def frontend_evidence(self, snapshot, distribution, evidence, env):
        jar_sha = builder.sha(distribution/"lib/desktop.jar")
        report = frontend_fixture(jar_sha, 2)
        for scenario in report["scenarios"]:
            for image in scenario["screenshots"]:
                (evidence/image).write_bytes(PNG)
        (evidence/"report.json").write_text(json.dumps(report))
        quick = evidence.with_name("ui-regression")
        quick.mkdir()
        (quick/"report.json").write_text(json.dumps(quick_ui_fixture()))
        return builder.verify_frontend_report(evidence, jar_sha), builder.verify_quick_report(quick)

    @staticmethod
    def stable_zip(path, entries):
        with ZipFile(path, "w") as archive:
            for name, data in entries.items():
                info = ZipInfo(name, date_time=(2020, 1, 1, 0, 0, 0))
                info.compress_type = 8
                archive.writestr(info, data)

    def stable_gradle(self, snapshot, version, code, env, log, **kwargs):
        names = ("device/android/build.gradle.kts", "version.properties")
        manifest = "\n".join(builder.sha(snapshot/n)+"  "+n for n in names).encode()
        fingerprint = hashlib.sha256(manifest).hexdigest()
        for relative in ("device/android/build/outputs/apk/internal/app-internal.apk",
                         "device/windows/build/install/reduction/lib/desktop.jar"):
            target = snapshot/relative
            target.parent.mkdir(parents=True, exist_ok=True)
            self.stable_zip(target, {"reduction-source-manifest.txt": manifest,
                                     "reduction-source-version.txt": fingerprint})

    def stable_windows(self, source, dist, out, version, channel, *, source_version):
        jar = dist/"lib/desktop.jar"
        package = out/"fixture.zip"
        release_id = version + "-" + "a"*32
        manifest = dict(schema=2, releaseId=release_id, sourceVersion=source_version,
                        channel=channel, files={"lib/desktop.jar":builder.sha(jar)})
        self.stable_zip(package, {"bundle/lib/desktop.jar": jar.read_bytes(),
                                  "bundle/release-id.txt": release_id.encode(),
                                  "bundle/release-manifest.json": json.dumps(manifest).encode()})
        (out/"windows-receipt.json").write_text(json.dumps({"sourceVersion":source_version}))
        return package

    def build_resumable(self, state, fail_windows, calls, fingerprint="a"*64):
        def materialize(snapshot, repo):
            calls["materialize"] += 1
            return {}
        def gradle(snapshot, version, code, env, log, **kwargs):
            calls["gradle"] += 1
            calls.setdefault("verifyGate", []).append(kwargs.get("verify_gate", True))
            self.fake_gradle(snapshot, version, code, env, log)
        def verify_android(*args):
            calls["platformVerification"] += 1
            return "a"*64
        def frontend(snapshot, distribution, evidence, env):
            calls["frontend"] += 1
            return self.frontend_evidence(snapshot, distribution, evidence, env)
        def windows(*args, **kwargs):
            calls["windows"] += 1
            if fail_windows[0]:
                raise RuntimeError("Windows check failed")
            return self.fake_windows(*args, **kwargs)
        with patch.object(builder, "gate_fingerprint",
                          return_value={"fingerprint": fingerprint, "inputs": {"fixture": True}}), \
                patch.object(builder, "materialize_inputs", side_effect=materialize), \
                patch.object(builder, "gradle", side_effect=gradle), \
                patch.object(builder, "verify_android_desktop", side_effect=verify_android), \
                patch.object(builder, "verify_frontend", side_effect=frontend), \
                patch("windows_candidate.build_windows", side_effect=windows):
            return builder.build_internal(self.repo, state)

    @unittest.skipUnless(shutil.which("npm") and shutil.which("node"), "requires npm and Node")
    def test_frontend_runs_quick_ui_and_browserless_check_in_empty_evidence_directory(self):
        self.write("dev/checks/package.json", json.dumps({
            "name": "fixture", "scripts": {"test:ui": "node integration/ui-pipeline.mjs"}}))
        self.write("dev/checks/device/windows/quick-template.json", json.dumps(quick_ui_fixture()))
        self.write("dev/checks/integration/ui-pipeline.mjs", '''
import assert from "node:assert/strict";
import {copyFileSync, mkdirSync} from "node:fs";
import {join} from "node:path";
const [mode, output, dir] = process.argv.slice(2);
assert.deepEqual([mode, output], ["--quick", "--output"]);
mkdirSync(dir);
copyFileSync(new URL("../device/windows/quick-template.json", import.meta.url), join(dir, "report.json"));''')
        self.write("dev/checks/package-lock.json", json.dumps({
            "name": "fixture", "lockfileVersion": 3, "packages": {"": {"name": "fixture"}}}))
        snapshot = self.root / "frozen"
        archive = self.root / "source.tar"
        write_source_archive(self.repo, archive, inventory(self.repo))
        snapshot.mkdir()
        unpack_source(archive, snapshot, builder.sha(archive))
        for name in httpcheck.ASSETS:
            target = snapshot / "build/generated/webAssets" / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text("fixture content " + name + "\n")
        evidence = self.root / "batch" / "journey"
        evidence.mkdir(parents=True)
        distribution = snapshot / "device/windows/build/install/reduction"
        jar = distribution / "lib/desktop.jar"
        jar.parent.mkdir(parents=True)
        jar.write_bytes(b"frozen fixture jar")
        fake_java = self.root / "fake-java"
        fake_java.write_text("#!/bin/sh\nexit 0\n")
        fake_java.chmod(0o755)
        env = {**os.environ, "HOME": str(self.root), "REDUCTION_WINDOWS_JAVA": str(fake_java),
               "NPM_CONFIG_OFFLINE": "true",
               "NPM_CONFIG_CACHE": str(self.root / "npm-cache"), "NPM_CONFIG_USERCONFIG": os.devnull}

        def fake_http(source, selected, target, java, **kwargs):
            return write_http_evidence(source, selected, target)

        with patch.dict(os.environ, {"CHROME_PATH": "/fixture/chrome"}), \
                patch.object(httpcheck, "run", side_effect=fake_http):
            builder.verify_frontend(snapshot, distribution, evidence, env)
        expected = http_frontend_fixture(builder.sha(jar), httpcheck.asset_manifest(snapshot))
        self.assertEqual(json.loads((evidence / "report.json").read_text()), expected)
        self.assertEqual(json.loads((evidence / "asset-manifest.json").read_text())["assets"], expected["scenarios"][0]["assets"])
        self.assertTrue((evidence.parent / "npm.log").is_file())
        self.assertEqual(json.loads((evidence.parent / "ui-regression/report.json").read_text()), quick_ui_fixture())
        # Even an exit code of zero cannot admit a missing or failing quick report.
        quick_template = snapshot / "dev/checks/device/windows/quick-template.json"
        quick_template.write_text(json.dumps({**quick_ui_fixture(), "status": "failed"}))
        rejected = self.root / "incorrect-exit-zero" / "journey"
        rejected.mkdir(parents=True)
        with self.assertRaisesRegex(ValueError, "passing quick UI report"):
            builder.verify_frontend(snapshot, distribution, rejected, env)
        self.assertFalse((rejected / "report.json").exists())
        (snapshot / "dev/checks/integration/ui-pipeline.mjs").write_text("process.exit(19)")
        retry = self.root / "retry" / "journey"
        retry.mkdir(parents=True)
        with self.assertRaises(subprocess.CalledProcessError):
            builder.verify_frontend(snapshot, distribution, retry, env)
        self.assertFalse((retry / "report.json").exists())
        def mutating_http(source, selected, target, java, **kwargs):
            write_http_evidence(source, selected, target)
            (selected / "lib/desktop.jar").write_bytes(b"another build")

        with patch("internal_build.subprocess.run"), patch.object(builder, "windows_java_runs", return_value=True), \
                patch.object(httpcheck, "run", side_effect=mutating_http):
            with self.assertRaisesRegex(ValueError, "frozen desktop JAR"):
                builder.verify_frontend(snapshot, distribution, evidence, env)

    def test_frontend_not_run_is_recorded_and_the_candidate_stays_unsealed(self):
        # Keep the real platform decision but give it the environment of a host that cannot
        # start the Windows distribution. It must record the reason before npm, not crash.
        real_frontend = builder.verify_frontend

        def without_windows_host(snapshot, distribution, evidence, env):
            return real_frontend(snapshot, distribution, evidence,
                                 {**env, "REDUCTION_WINDOWS_JAVA": "", "REDUCTION_WINDOWS_JAVA_HOME": ""})

        with patch.object(builder, "materialize_inputs", return_value={}), \
                patch.object(builder, "gradle", side_effect=self.fake_gradle), \
                patch.object(builder, "verify_android_desktop", return_value="a" * 64), \
                patch.object(builder, "verify_frontend", side_effect=without_windows_host):
            with self.assertRaisesRegex(builder.FrontendNotRun, "not-run: Windows Java required"):
                builder.build_internal(self.repo, self.state)
        failure = json.loads((self.state / "internal/last-failure.json").read_text())
        self.assertEqual(builder.FRONTEND_PLATFORM_NOT_RUN, failure["error"])
        self.assertEqual("not-run", failure["frontend"]["status"])
        self.assertEqual(builder.FRONTEND_PLATFORM_NOT_RUN, failure["frontend"]["reason"])
        receipt = self.state / "internal" / failure["frontend"]["receipt"]
        self.assertTrue(receipt.is_file())
        self.assertEqual("not-run", json.loads(receipt.read_text())["status"])
        self.assertNotIn("frontendEvidence", failure)
        self.assertNotIn("frontendLog", failure)
        self.assertFalse((self.state / "internal" / failure["candidate"]).exists())

    def test_publish_reuse_fail_backoff_retry_new_source_and_restart(self):
        self.write("shared/application/src/main/A.kt", "dirty before sealing\r\n")
        self.write("dev/checks/device/windows/extra.ps1", "untracked verification fixture\n")
        ci_distribution = self.root / "ci-distribution"

        def compile_fixture(snapshot, version, code, env, log, **kwargs):
            self.fake_gradle(snapshot, version, code, env, log)
            if not ci_distribution.exists():
                shutil.copytree(snapshot / "device/windows/build/install/reduction", ci_distribution)

        sdk = self.root/"sdk/build-tools/35.0.0"
        sdk.mkdir(parents=True)
        for name, data in {
            "apksigner":"#!/bin/sh\nexit 0\n",
            "aapt":"#!/bin/sh\necho \"package: name='com.mindtravel.deepseekassistant.internal' versionCode='$EXPECTED_INTERNAL_CODE' versionName='1.2.3'\"\n",
        }.items():
            (sdk/name).write_text(data)
            (sdk/name).chmod(0o755)
        original_env = builder.build_environment
        counter = [73]
        def build_env(work, internal):
            return {**original_env(work, internal), "ANDROID_HOME":str(sdk.parent.parent),
                    "EXPECTED_INTERNAL_CODE":str(counter[0])}
        def frontend_gate(snapshot, distribution, evidence, env):
            self.assertEqual(distribution, snapshot / "device/windows/build/install/reduction")
            self.assertTrue((distribution / "lib/desktop.jar").is_file())
            self.assertEqual(list(evidence.iterdir()), [])
            jar_sha = builder.sha(distribution / "lib/desktop.jar")
            report = frontend_fixture(jar_sha, 2)
            for scenario in report["scenarios"]:
                for image in scenario["screenshots"]:
                    (evidence / image).write_bytes(PNG)
            (evidence / "report.json").write_text(json.dumps(report))
            quick = evidence.with_name("ui-regression")
            quick.mkdir()
            (quick / "report.json").write_text(json.dumps(quick_ui_fixture()))
            return builder.verify_frontend_report(evidence, jar_sha), builder.verify_quick_report(quick)
        with patch.object(builder, "materialize_inputs", return_value={}), \
             patch.object(builder, "build_environment", side_effect=build_env), \
             patch.object(builder, "gradle", side_effect=compile_fixture) as gradle, \
             patch.object(builder, "verify_frontend", side_effect=frontend_gate) as frontend, \
             patch("windows_candidate.build_windows", side_effect=self.fake_windows) as windows:
            first = builder.build_internal(self.repo, self.state)
            self.assertEqual(3, first["verificationSchema"])
            self.assertEqual(first["head"], self.git("rev-parse", "HEAD").stdout.decode().strip())
            self.assertRegex(first["dirty"], r"^[0-9a-f]{64}$")
            current = self.state/"internal/latest.json"
            sealed = self.state/"internal"/first['candidate']
            self.assertEqual(first, json.loads((sealed/"candidate.json").read_text()))
            self.assertEqual(first, builder.build_internal(self.repo, self.state))
            self.assertEqual(1, gradle.call_count)
            self.assertEqual(builder.sha(sealed/"source.tar"), first["sourceTarSha256"])
            self.assertEqual(builder.sha(ci_distribution / "lib/desktop.jar"), first["desktopJarSha256"])
            ci = self.root / "ci-inputs"
            write_ci_inputs(self.repo, ci_distribution, ci)
            ci_receipt = json.loads((ci / "inputs.json").read_text())
            self.assertEqual(ci_receipt["sourceVersion"], first["sourceVersion"])
            self.assertEqual(ci_receipt["source.tar"], first["sourceTarSha256"])
            self.assertEqual((ci / "source.tar").read_bytes(), (sealed / "source.tar").read_bytes())
            self.assertEqual(builder.sha(sealed/"windows-receipt.json"), first["windowsReceiptSha256"])
            self.assertEqual(builder.sha(self.state / "internal" / first["frontendEvidence"] / "report.json"),
                             first["frontendReportSha256"])
            quick_record = self.state / "internal" / first["uiRegressionEvidence"] / "report.json"
            self.assertEqual(first["uiRegressionReportSha256"], builder.sha(quick_record))
            quick_fields = {"uiRegressionReportSha256", "uiRegressionEvidence"}
            previous_journey = {k:v for k,v in first.items() if k not in quick_fields | {"verificationSchema"}}
            builder.verify_stored(sealed, previous_journey)
            legacy = {k:v for k,v in previous_journey.items() if k not in ("frontendEvidence", "frontendReportSha256")}
            builder.verify_stored(sealed, legacy)
            for key in quick_fields:
                with self.subTest(missing=key), self.assertRaisesRegex(ValueError, "quick UI"):
                    builder.verify_stored(sealed, {k:v for k,v in first.items() if k != key})
            with self.assertRaisesRegex(ValueError, "quick UI evidence path"):
                builder.verify_stored(sealed, {**first, "uiRegressionEvidence": "../other-attempt/ui-regression"})
            quick_bytes = quick_record.read_bytes()
            quick_record.unlink()
            with self.assertRaisesRegex(ValueError, "Missing or linked quick UI report"):
                builder.build_internal(self.repo, self.state)
            quick_record.write_bytes(quick_bytes + b"\n")
            with self.assertRaisesRegex(ValueError, "quick UI report digest differs"):
                builder.build_internal(self.repo, self.state)
            quick_record.write_bytes(quick_bytes)
            with self.assertRaisesRegex(ValueError, "report digest differs"):
                builder.verify_stored(sealed, {**first, "frontendReportSha256": "0" * 64})
            report_file = self.state / "internal" / first["frontendEvidence"] / "report.json"
            original_bytes = report_file.read_bytes()
            report_file.write_bytes(original_bytes + b"\n")
            with self.assertRaisesRegex(ValueError, "report digest differs"):
                builder.build_internal(self.repo, self.state)
            report_file.write_bytes(original_bytes)
            for path in [first["frontendEvidence"].replace(first["candidate"], "0"*64), "../elsewhere", str(report_file.parent)]:
                with self.assertRaisesRegex(ValueError, "frontend evidence"):
                    builder.verify_stored(sealed, {**first, "frontendEvidence": path})
            linked_attempt = report_file.parent.parent.parent / "linked-attempt"
            linked_attempt.symlink_to(report_file.parent.parent, target_is_directory=True)
            with self.assertRaisesRegex(ValueError, "linked stored frontend evidence"):
                builder.verify_stored(sealed, {**first, "frontendEvidence":
                    (linked_attempt / "journey").relative_to(self.state/"internal").as_posix()})
            self.assertEqual(1, frontend.call_count)
            raw = current.read_bytes()
            self.write("device/android/src/main/N.kt", "pending")
            counter[0] = 74
            windows.side_effect = RuntimeError("Windows check failed")
            with self.assertRaisesRegex(RuntimeError, "Windows check"):
                builder.build_internal(self.repo, self.state)
            self.assertEqual(raw,current.read_bytes())
            failed_candidate = json.loads((self.state/"internal/last-failure.json").read_text())["candidate"]
            resume = self.state/"internal"/builder.resume_name(failed_candidate)
            self.assertTrue(resume.is_dir())
            self.assertEqual("frontend", builder.receipt(resume/"stage.json")["phase"])
            with self.assertRaisesRegex(RuntimeError, "Windows check"):
                builder.build_internal(self.repo, self.state)
            self.assertEqual(2, gradle.call_count)
            self.assertEqual(2, frontend.call_count)
            self.write("device/android/src/main/N.kt", "revised")
            windows.side_effect = self.fake_windows
            second = builder.build_internal(self.repo, self.state)
            self.assertEqual(74, second["versionCode"])
            self.assertNotEqual(first["candidate"],second["candidate"])
            current.write_bytes(raw)  # immutable candidate committed before pointer update
            self.assertEqual(second, builder.build_internal(self.repo,self.state))
            self.assertEqual(second,json.loads(current.read_bytes()))
            (self.repo/"device/android/src/main/N.kt").unlink()
            second_report = self.state / "internal" / second["frontendEvidence"] / "report.json"
            second_bytes = second_report.read_bytes()
            second_report.write_bytes(second_bytes + b"\n")
            with self.assertRaisesRegex(ValueError, "report digest differs"):
                builder.build_internal(self.repo, self.state)
            second_report.write_bytes(second_bytes)
            self.assertEqual(second,builder.build_internal(self.repo,self.state))
            self.assertEqual(second,json.loads(current.read_bytes()))
            self.assertEqual(3,gradle.call_count)
            def failed_frontend(*args):
                frontend_gate(*args)
                raise subprocess.CalledProcessError(17, "test:frontend")
            frontend.side_effect = failed_frontend
            counter[0] = 75
            self.write("device/android/src/main/N.kt", "frontend regression")
            with self.assertRaises(subprocess.CalledProcessError):
                builder.build_internal(self.repo, self.state)
            failure_path = self.state / "internal/last-failure.json"
            failed = json.loads(failure_path.read_text())
            self.assertFalse((self.state / "internal" / failed["candidate"]).exists())
            with self.assertRaises(subprocess.CalledProcessError):
                builder.build_internal(self.repo, self.state)
            retried = json.loads(failure_path.read_text())
            self.assertNotEqual(failed["frontendEvidence"], retried["frontendEvidence"])
            for attempt in [failed, retried]:
                self.assertTrue((self.state / "internal" / attempt["frontendEvidence"] / "desktop-mouse-restored.png").is_file())
                self.assertTrue((self.state / "internal" / attempt["uiRegressionEvidence"] / "report.json").is_file())
            self.assertEqual(second, json.loads(current.read_text()))

            def failed_quick_gate(snapshot, distribution, evidence, env):
                quick = evidence.with_name("ui-regression")
                quick.mkdir()
                (quick / "report.json").write_text(json.dumps({**quick_ui_fixture(), "status":"failed"}))
                (evidence.parent / "npm.log").write_text("Quick UI checks failed")
                builder.verify_quick_report(quick)
            frontend.side_effect = failed_quick_gate
            self.write("device/android/src/main/N.kt", "quick UI regression")
            with self.assertRaisesRegex(ValueError, "passing quick UI report"):
                builder.build_internal(self.repo, self.state)
            failed = json.loads(failure_path.read_bytes())
            self.assertNotIn("frontendEvidence", failed)  # The host journey never ran.
            self.assertTrue((self.state / "internal" / failed["frontendLog"]).is_file())
            self.assertEqual("failed", builder.receipt(self.state / "internal" / failed["uiRegressionEvidence"] / "report.json")["status"])
            self.assertFalse((self.state / "internal" / failed["candidate"]).exists())
            self.assertEqual(second, json.loads(current.read_text()))

    def test_abrupt_exit_resumes_frozen_source_and_rejects_a_damaged_checkpoint(self):
        # This worker exits in the real process after archive commit, without a Python finally.
        import multiprocessing
        context = multiprocessing.get_context("fork")
        def interrupted():
            with patch.object(builder, "materialize_inputs", return_value={}), \
                    patch.object(builder, "gradle", side_effect=lambda *args, **kwargs: os._exit(23)):
                builder.build_internal(self.repo, self.state)
        worker = context.Process(target=interrupted)
        worker.start()
        try:
            worker.join(15)
            self.assertEqual(worker.exitcode, 23)
        finally:
            if worker.is_alive():
                worker.kill()
                worker.join()
        previous, = builder.pending_internal(self.state)
        self.assertFalse(previous["workerRunning"])
        self.assertEqual(previous["workerPid"], worker.pid)
        self.assertEqual(previous["phase"], "materialize")
        internal = self.state / "internal"
        archive, = internal.glob(".frozen-*/source.tar")
        original = archive.read_bytes()
        archive.write_bytes(original + b"damaged")
        with self.assertRaisesRegex(ValueError, "frozen source archive changed"):
            builder.build_internal(self.repo, self.state)
        archive.write_bytes(original)
        manifest = archive.parent / "inputs.json"
        manifest_bytes = manifest.read_bytes()
        manifest.write_text("{}")
        with self.assertRaisesRegex(ValueError, "checkpoint inventory changed"):
            builder.build_internal(self.repo, self.state)
        manifest.write_bytes(manifest_bytes)
        stage_path = archive.parent / "stage.json"
        stage_bytes = stage_path.read_bytes()
        stage = json.loads(stage_bytes)
        stage_path.write_text(json.dumps({**stage, "checkout": str(self.root / "elsewhere")}))
        with self.assertRaisesRegex(ValueError, "different checkout"):
            builder.build_internal(self.repo, self.state)
        stage_path.write_text(json.dumps({**stage, "branch": "other"}))
        with self.assertRaisesRegex(ValueError, "different checkout"):
            builder.build_internal(self.repo, self.state)
        stage_path.write_bytes(stage_bytes)

        def check_recovered(snapshot, *args, **kwargs):
            self.assertEqual((snapshot / "shared/application/src/main/A.kt").read_text(), "before\n")
            recovered, = builder.pending_internal(self.state)
            self.assertEqual(recovered["candidate"], previous["candidate"])
            self.assertEqual(recovered["firstWorkerPid"], worker.pid)
            self.assertNotEqual(recovered["runReceipt"], previous["runReceipt"])
            self.assertTrue(recovered["workerRunning"])
            raise subprocess.CalledProcessError(29, "fixture")
        with patch.object(builder, "materialize_inputs", return_value={}), \
                patch.object(builder, "gradle", side_effect=check_recovered), \
                self.assertRaises(subprocess.CalledProcessError):
            builder.build_internal(self.repo, self.state)
        self.assertEqual(builder.pending_internal(self.state), [])
        self.assertEqual(json.loads(Path(previous["runReceipt"]).read_bytes())["outcome"], "interrupted")
        runs = [json.loads(path.read_bytes()) for path in (internal/"build-runs"/previous["candidate"]).glob("*/run.json")]
        failed, = [row for row in runs if row["outcome"] == "failed"]
        self.assertEqual(failed["exitCode"], 29)
        self.assertTrue(Path(failed["log"]).samefile(internal / "last-build.log"))
        self.assertFalse(Path(previous["log"]).samefile(internal / "last-build.log"))

    def checkpoint_fixture(self, name, inputs):
        folder = self.root / name
        folder.mkdir()
        (folder / "source.tar").write_bytes(b"frozen source")
        stage = {"candidate": builder.source_id(inputs), "sourceTarSha256": builder.sha(folder / "source.tar"),
                 "checkout": str(self.repo), "branch": "main"}
        (folder / "stage.json").write_text(json.dumps(stage))
        (folder / "inputs.json").write_text(json.dumps(inputs))
        return folder, stage

    def test_recoverable_checkpoint_requires_the_live_inventory_candidate(self):
        inputs_a = {"shared/application/src/main/A.kt": ["a" * 64, 0o644]}
        inputs_b = {"shared/application/src/main/A.kt": ["b" * 64, 0o644]}
        folder, stage = self.checkpoint_fixture("checkpoint", inputs_a)
        self.assertTrue(builder.recoverable_checkpoint(folder, inputs_a, stage))
        self.assertFalse(builder.recoverable_checkpoint(folder, inputs_b, stage))

    def test_recoverable_checkpoint_fails_closed_on_damage(self):
        inputs = {"shared/application/src/main/A.kt": ["a" * 64, 0o644]}
        for case, message in (("missing-file", "Invalid internal checkpoint files"),
                              ("changed-archive", "frozen source archive changed"),
                              ("changed-inventory", "checkpoint inventory changed")):
            with self.subTest(case=case):
                folder, stage = self.checkpoint_fixture("checkpoint-" + case, inputs)
                if case == "missing-file":
                    (folder / "source.tar").unlink()
                elif case == "changed-archive":
                    (folder / "source.tar").write_bytes(b"other")
                else:
                    (folder / "inputs.json").write_text("{}")
                with self.assertRaisesRegex(ValueError, message):
                    builder.recoverable_checkpoint(folder, inputs, stage)

    def test_recoverable_checkpoint_follows_the_inventory_candidate_not_the_head(self):
        inputs = {"shared/application/src/main/A.kt": ["a" * 64, 0o644]}
        other = {"shared/application/src/main/A.kt": ["b" * 64, 0o644]}
        folder, stage = self.checkpoint_fixture("checkpoint-head", inputs)
        stage["head"] = "new-head"
        self.assertFalse(builder.recoverable_checkpoint(folder, other, stage))
        stage["head"] = "old-head"
        self.assertTrue(builder.recoverable_checkpoint(folder, inputs, stage))

    def test_checkpoint_from_older_source_is_abandoned_and_the_live_source_is_frozen(self):
        import multiprocessing
        context = multiprocessing.get_context("fork")
        def interrupted():
            with patch.object(builder, "materialize_inputs", return_value={}), \
                    patch.object(builder, "gradle", side_effect=lambda *args, **kwargs: os._exit(23)):
                builder.build_internal(self.repo, self.state)
        worker = context.Process(target=interrupted)
        worker.start()
        try:
            worker.join(15)
            self.assertEqual(worker.exitcode, 23)
        finally:
            if worker.is_alive():
                worker.kill()
                worker.join()
        previous, = builder.pending_internal(self.state)
        internal = self.state / "internal"
        checkpoint, = internal.glob(".frozen-*")
        self.write("shared/application/src/main/A.kt", "newer source\n")
        live_inputs = inventory(self.repo)
        live_candidate = builder.source_id(live_inputs)
        self.assertNotEqual(previous["candidate"], live_candidate)
        self.assertFalse(builder.recoverable_checkpoint(checkpoint, live_inputs, previous))
        self.assertTrue(builder.recoverable_checkpoint(
            checkpoint, builder.receipt(checkpoint / "inputs.json"), previous))
        calls = {"materialize": 0, "gradle": 0, "platformVerification": 0, "frontend": 0, "windows": 0}
        result = self.build_resumable(self.state, [False], calls)
        self.assertEqual(live_candidate, result["candidate"])
        self.assertNotEqual(previous["sourceTarSha256"], result["sourceTarSha256"])
        self.assertFalse(checkpoint.exists())
        self.assertEqual(builder.pending_internal(self.state), [])
        sealed = internal / live_candidate / "source.tar"
        unpacked = self.root / "unpacked"
        unpacked.mkdir()
        unpack_source(sealed, unpacked, builder.sha(sealed))
        self.assertEqual("newer source\n", (unpacked / "shared/application/src/main/A.kt").read_text())

    def test_materialize_uses_recipe_checksums_and_isolates_unpack(self):
        import io
        import re
        snapshot = self.root/"consumer"
        scripts = snapshot/"dev/build/models"
        scripts.mkdir(parents=True)
        recipe = (Path(builder.__file__).resolve().parents[2]/"dev/build/models/fetch-models.sh").read_text(encoding="utf-8")
        cache = self.root/"cache"
        cache.mkdir()
        for key, group in (("ENGLISH","english"),("CHINESE","chinese")):
            dirname = next(line.split("=",1)[1] for line in recipe.splitlines() if line.startswith(key+"_DIR="))
            archive = cache/f"kws-{group}.tar.bz2"
            with tarfile.open(archive,"w:bz2") as t:
                for name in ("encoder.int8.onnx","decoder.int8.onnx","joiner.int8.onnx","tokens.txt"):
                    data = (group+name).encode()
                    header = tarfile.TarInfo(dirname+"/"+name)
                    header.size = len(data)
                    t.addfile(header, io.BytesIO(data))
            recipe = re.sub(rf"^{key}_SHA=.*$", key+"_SHA="+builder.sha(archive), recipe, flags=re.M)
        for key,path in (("LIBRARY","device/android/libs/sherpa-onnx-arm64.aar"),("VAD","device/android/src/main/assets/vad/silero_vad.onnx")):
            self.write(path,key)
            recipe = re.sub(rf"^{key}_SHA=.*$", key+"_SHA="+builder.sha(self.repo/path), recipe, flags=re.M)
        (scripts/"fetch-models.sh").write_text(recipe)
        with patch.dict(os.environ,{"REDUCTION_MODEL_CACHE":str(cache)}), patch.object(Path,"home",return_value=self.root):
            hashes = builder.materialize_inputs(snapshot,self.repo)
            self.assertEqual(12,len(hashes))
            self.assertEqual(b"englishencoder.int8.onnx",(snapshot/"device/android/src/main/assets/kws-en/encoder.onnx").read_bytes())
            self.assertFalse((cache/"unpacked").exists())
            (cache/"kws-chinese.tar.bz2").write_bytes(b"invalid")
            with self.assertRaisesRegex(ValueError,"passed fetch-models"):
                builder.materialize_inputs(snapshot,self.repo)

    def test_changed_compiled_manifest_is_rejected(self):
        self.fake_gradle(self.repo,"1.2.3",73,{"REDUCTION_DATA_DIR":"fixture"},None)
        apk = self.repo/"device/android/build/outputs/apk/internal/app-internal.apk"
        jar = self.repo/"device/windows/build/install/reduction/lib/desktop.jar"
        with self.assertRaisesRegex(ValueError,"Build input missing or excluded"):
            builder.verify_android_desktop(self.repo,apk,jar,"1.2.3",73,{},{})
        hashes = {name: builder.sha(self.repo / name) for name in ("device/android/build.gradle.kts", "version.properties")}
        hashes["version.properties"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "Build input changed after compilation: version.properties"):
            builder.verify_android_desktop(self.repo,apk,jar,"1.2.3",73,{},hashes)

    def test_windows_failure_keeps_the_finished_phases_for_the_next_run(self):
        calls = {"materialize":0, "gradle":0, "platformVerification":0, "frontend":0, "windows":0}
        fail_windows = [True]
        with self.assertRaisesRegex(RuntimeError, "Windows check failed"):
            self.build_resumable(self.state, fail_windows, calls)
        internal = self.state/"internal"
        failed = json.loads((internal/"last-failure.json").read_text())
        resume = internal/builder.resume_name(failed["candidate"])
        self.assertTrue(resume.is_dir())
        stage = builder.receipt(resume/"stage.json")
        self.assertEqual("frontend", stage["phase"])
        for name in ("versionName", "versionCode", "sealedInputs", "androidSource", "frontendReportSha256",
                     "uiRegressionReportSha256", "frontendEvidence"):
            self.assertIn(name, stage)
        finished = dict(calls)
        fail_windows[0] = False
        result = self.build_resumable(self.state, fail_windows, calls)
        self.assertEqual(failed["candidate"], result["candidate"])
        self.assertEqual(finished["materialize"], calls["materialize"])
        self.assertEqual(finished["gradle"], calls["gradle"])
        self.assertEqual(finished["platformVerification"], calls["platformVerification"])
        self.assertEqual(finished["frontend"], calls["frontend"])
        self.assertEqual(finished["windows"] + 1, calls["windows"])
        self.assertFalse(resume.exists())

    def test_the_resume_folder_leaves_room_for_windows_tools_to_read_the_source(self):
        # Beta 1.0.163: the Windows packager could not open a tracked file whose
        # \\\\wsl.localhost path, under a folder named by the whole candidate, was 271 characters.
        candidate = "4c49d6b49e1dd5eaf613da69092c29fc87068516323e36e1ebb9d426480ec117"
        self.assertEqual(builder.resume_name(candidate), ".resume-4c49d6b49e1dd5ea")
        self.assertLessEqual(len(builder.resume_name(candidate)), len(".work") + 20)

    def test_changed_source_archive_discards_the_resume_directory_and_starts_clean(self):
        calls = {"materialize":0, "gradle":0, "platformVerification":0, "frontend":0, "windows":0}
        fail_windows = [True]
        with self.assertRaisesRegex(RuntimeError, "Windows check failed"):
            self.build_resumable(self.state, fail_windows, calls)
        internal = self.state/"internal"
        failed = json.loads((internal/"last-failure.json").read_text())
        resume = internal/builder.resume_name(failed["candidate"])
        stage = json.loads((resume/"stage.json").read_text())
        stage["sourceTarSha256"] = "0"*64
        (resume/"stage.json").write_text(json.dumps(stage))
        finished = dict(calls)
        fail_windows[0] = False
        result = self.build_resumable(self.state, fail_windows, calls)
        self.assertEqual(failed["candidate"], result["candidate"])
        self.assertEqual(finished["materialize"] + 1, calls["materialize"])
        self.assertEqual(finished["gradle"] + 1, calls["gradle"])
        self.assertEqual(finished["frontend"] + 1, calls["frontend"])
        self.assertFalse(resume.exists())

    def test_doctored_resumed_snapshot_fails_the_frozen_input_check(self):
        calls = {"materialize":0, "gradle":0, "platformVerification":0, "frontend":0, "windows":0}
        fail_windows = [True]
        with self.assertRaisesRegex(RuntimeError, "Windows check failed"):
            self.build_resumable(self.state, fail_windows, calls)
        internal = self.state/"internal"
        failed = json.loads((internal/"last-failure.json").read_text())
        resume = internal/builder.resume_name(failed["candidate"])
        self.assertTrue((resume/"source/version.properties").is_file())
        (resume/"source/version.properties").write_text("versionName=9.9.9\nversionCode=999\n")
        fail_windows[0] = False
        with self.assertRaisesRegex(ValueError, "Frozen input was modified by a build step: version.properties"):
            self.build_resumable(self.state, fail_windows, calls)
        self.assertTrue(resume.is_dir())
        self.assertFalse((internal/failed["candidate"]).exists())

    def test_ic17_sealed_candidate_retains_and_verifies_the_desktop_distribution(self):
        calls = {"materialize":0, "gradle":0, "platformVerification":0, "frontend":0, "windows":0}
        result = self.build_resumable(self.state, [False], calls)
        folder = self.state/"internal"/result["candidate"]
        entry = result["desktopDistribution"]
        self.assertEqual(entry["sourceId"], result["candidate"])
        self.assertTrue((folder/entry["name"]).is_file())
        builder.verify_stored(folder, result)
        (folder/entry["name"]).chmod(0o600)
        (folder/entry["name"]).write_bytes(b"tampered")
        with self.assertRaisesRegex(ValueError, "desktop distribution"):
            builder.verify_stored(folder, result)

    def test_resumed_receipt_fields_match_a_clean_build_for_the_same_source(self):
        calls = {"materialize":0, "gradle":0, "platformVerification":0, "frontend":0, "windows":0}
        fail_windows = [False]
        def materialize(snapshot, repo):
            calls["materialize"] += 1
            return {}
        def gradle(snapshot, version, code, env, log, **kwargs):
            calls["gradle"] += 1
            self.stable_gradle(snapshot, version, code, env, log)
        def verify_android(*args):
            calls["platformVerification"] += 1
            return "a"*64
        def frontend(snapshot, distribution, evidence, env):
            calls["frontend"] += 1
            return self.frontend_evidence(snapshot, distribution, evidence, env)
        def windows(*args, **kwargs):
            calls["windows"] += 1
            if fail_windows[0]:
                raise RuntimeError("Windows check failed")
            return self.stable_windows(*args, **kwargs)
        with patch.object(builder, "gate_fingerprint",
                          return_value={"fingerprint": "a"*64, "inputs": {"fixture": True}}), \
                patch.object(builder, "materialize_inputs", side_effect=materialize), \
                patch.object(builder, "gradle", side_effect=gradle), \
                patch.object(builder, "verify_android_desktop", side_effect=verify_android), \
                patch.object(builder, "verify_frontend", side_effect=frontend), \
                patch("windows_candidate.build_windows", side_effect=windows):
            clean = builder.build_internal(self.repo, self.root/"clean-state")
            fail_windows[0] = True
            with self.assertRaisesRegex(RuntimeError, "Windows check failed"):
                builder.build_internal(self.repo, self.root/"resume-state")
            fail_windows[0] = False
            resumed = builder.build_internal(self.repo, self.root/"resume-state")
        self.assertEqual(clean["candidate"], resumed["candidate"])
        volatile = {"buildRun", "frontendEvidence", "uiRegressionEvidence", "gateReused"}
        def fields(receipt):
            return {name:value for name,value in receipt.items() if name not in volatile}
        self.assertEqual(fields(clean), fields(resumed))
        self.assertEqual(json.dumps(fields(clean), sort_keys=True, separators=(",", ":")),
                         json.dumps(fields(resumed), sort_keys=True, separators=(",", ":")))

    def gate_calls(self):
        return {"materialize": 0, "gradle": 0, "platformVerification": 0, "frontend": 0, "windows": 0}

    def gate_receipt(self, receipt_fingerprint, **changes):
        candidate = builder.source_id(inventory(self.repo))
        path = builder.gate_receipt_path(self.state, candidate, receipt_fingerprint)
        path.parent.mkdir(parents=True, exist_ok=True)
        record = {"schema": 1, "candidate": candidate, "fingerprint": receipt_fingerprint,
                  "status": "passed", "task": ":verifyRelease"}
        record.update(changes)
        path.write_text(json.dumps(record))
        return candidate, path

    def test_matching_gate_receipt_skips_verify_release_and_is_named_by_the_candidate_and_run(self):
        fingerprint = "b" * 64
        candidate, path = self.gate_receipt(fingerprint)
        calls = self.gate_calls()
        result = self.build_resumable(self.state, [False], calls, fingerprint=fingerprint)
        self.assertEqual(calls["verifyGate"], [False])
        self.assertEqual(str(path), result["gateReused"])
        sealed = json.loads((self.state / "internal" / candidate / "candidate.json").read_text())
        self.assertEqual(str(path), sealed["gateReused"])
        run = json.loads((self.state / "internal" / result["buildRun"]).read_text())
        self.assertEqual(str(path), run["gateReused"])
        # The matching receipt still lets the build tasks run.
        self.assertEqual(1, calls["gradle"])

    def test_only_a_matching_passed_receipt_skips_the_gate(self):
        cases = {
            "fingerprint": {"fingerprint": "c" * 64},
            "candidate": {"candidate": "0" * 64},
            "failed": {"status": "failed"},
            "other-task": {"task": ":other"},
        }
        for name, change in cases.items():
            with self.subTest(name=name):
                fingerprint = hashlib.sha256(name.encode()).hexdigest()
                state = self.root / ("gate-state-" + name)
                self.gate_receipt(fingerprint, **change)
                calls = self.gate_calls()
                result = self.build_resumable(state, [False], calls, fingerprint=fingerprint)
                self.assertEqual([True], calls["verifyGate"])
                self.assertNotIn("gateReused", result)
                written = json.loads(builder.gate_receipt_path(
                    state, builder.source_id(inventory(self.repo)), fingerprint).read_text())
                self.assertEqual("passed", written["status"])
                self.assertEqual(":verifyRelease", written["task"])

    def test_no_gate_reuse_forces_a_gate_run_and_still_records_the_new_receipt(self):
        fingerprint = "d" * 64
        _, path = self.gate_receipt(fingerprint)
        calls = self.gate_calls()
        with patch.dict(os.environ, {"REDUCTION_NO_GATE_REUSE": "1"}):
            result = self.build_resumable(self.state, [False], calls, fingerprint=fingerprint)
        self.assertEqual([True], calls["verifyGate"])
        self.assertNotIn("gateReused", result)
        self.assertEqual("passed", json.loads(path.read_text())["status"])

    def test_a_passed_gate_run_records_every_fingerprint_input_and_the_log(self):
        fingerprint = "e" * 64
        calls = self.gate_calls()
        result = self.build_resumable(self.state, [False], calls, fingerprint=fingerprint)
        self.assertEqual([True], calls["verifyGate"])
        candidate = builder.source_id(inventory(self.repo))
        record = json.loads(builder.gate_receipt_path(self.state, candidate, fingerprint).read_text())
        self.assertEqual({"schema": 1, "candidate": candidate, "fingerprint": fingerprint},
                         {key: record[key] for key in ("schema", "candidate", "fingerprint")})
        self.assertEqual("passed", record["status"])
        self.assertEqual(":verifyRelease", record["task"])
        self.assertIsInstance(record["durationSeconds"], (int, float))
        self.assertIn("at", record)
        self.assertLessEqual({"head", "dirty", "sourceTarSha256"}, set(record["sourceIdentity"]))
        self.assertTrue(record["log"].endswith("gradle.log"))
        self.assertEqual({"fixture": True}, record["inputs"])
        self.assertNotIn("gateReused", result)

    def test_gradle_reuse_still_requests_both_build_tasks(self):
        with patch.object(builder.subprocess, "run") as execute:
            builder.gradle(self.repo, "1.2.3", 73, {"PATH": "/bin"}, None, verify_gate=False)
        reused = execute.call_args.args[0]
        self.assertNotIn(":verifyRelease", reused)
        self.assertIn("--continue", reused)
        layout = builder.source_layout(self.repo)
        self.assertIn(layout.android_task + ":assembleInternal", reused)
        self.assertIn(layout.windows_task + ":installDist", reused)
        with patch.object(builder.subprocess, "run") as execute:
            builder.gradle(self.repo, "1.2.3", 73, {"PATH": "/bin"}, None, verify_gate=True)
        self.assertIn(":verifyRelease", execute.call_args.args[0])
        self.assertIn("--continue", execute.call_args.args[0])

    def test_gate_summary_reads_and_prints_every_failed_and_blocked_task(self):
        record = {"passed": 4,
                  "failed": [{"task": ":a:test", "message": "first"}, {"task": ":b:test", "message": "second"}],
                  "notRun": [{"task": ":c:verify", "reason": "blocked by :a:test"}]}
        path = self.repo / "build/reports/verify-release/summary.json"
        path.parent.mkdir(parents=True)
        path.write_text(json.dumps(record))
        self.assertEqual(record, builder.gate_summary(self.repo))
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            builder.print_gate_summary(record)
        text = output.getvalue()
        self.assertIn("gate summary: 4 passed, 2 failed, 1 not run", text)
        self.assertIn("FAILED :a:test: first", text)
        self.assertIn("FAILED :b:test: second", text)
        self.assertIn("NOT RUN :c:verify: blocked by :a:test", text)
        self.assertIsNone(builder.gate_summary(self.repo / "missing"))

    def test_frontend_and_windows_packaging_overlap_in_the_internal_build(self):
        spans = {}
        def materialize(snapshot, repo):
            return {}
        def gradle(snapshot, version, code, env, log, **kwargs):
            self.fake_gradle(snapshot, version, code, env, log)
        def verify_android(*args):
            return "a" * 64
        def frontend(snapshot, distribution, evidence, env):
            started = time.monotonic()
            try:
                time.sleep(0.2)
                return self.frontend_evidence(snapshot, distribution, evidence, env)
            finally:
                spans["frontend"] = (started, time.monotonic())
        def windows(*args, **kwargs):
            started = time.monotonic()
            try:
                time.sleep(0.2)
                return self.fake_windows(*args, **kwargs)
            finally:
                spans["windows"] = (started, time.monotonic())
        start = time.monotonic()
        with patch.object(builder, "gate_fingerprint",
                          return_value={"fingerprint": "a" * 64, "inputs": {}}), \
                patch.object(builder, "materialize_inputs", side_effect=materialize), \
                patch.object(builder, "gradle", side_effect=gradle), \
                patch.object(builder, "verify_android_desktop", side_effect=verify_android), \
                patch.object(builder, "verify_frontend", side_effect=frontend), \
                patch("windows_candidate.build_windows", side_effect=windows):
            builder.build_internal(self.repo, self.state)
        elapsed = time.monotonic() - start
        self.assertEqual({"frontend", "windows"}, set(spans))
        self.assertLess(elapsed, sum(end - begin for begin, end in spans.values()))
        self.assertTrue(spans["frontend"][0] < spans["windows"][1]
                        and spans["windows"][0] < spans["frontend"][1])

    def test_gate_fingerprint_fails_closed_when_an_input_cannot_be_measured(self):
        snapshot = self.root / "snapshot"
        (snapshot / "dev/build/gradle/wrapper").mkdir(parents=True)
        (snapshot / "dev/build/gradle/wrapper/gradle-wrapper.properties").write_text(
            "distributionUrl=https\\://services.gradle.org/distributions/gradle-8.9-bin.zip\n")
        env = {"PATH": "/bin", "JAVA_HOME": "/missing", "ANDROID_HOME": "/missing"}
        with patch.object(builder, "_java_version", return_value={"version": "fixture"}):
            self.assertIsNone(builder.gate_fingerprint(snapshot, env, {}))
        with patch.object(builder, "_java_version", return_value={"version": "fixture"}), \
                patch.object(builder, "_android_sdk", return_value={"path": "/sdk"}), \
                patch.object(builder, "_node_version", return_value={"version": "v22"}), \
                patch.object(builder, "_python_version", return_value={"version": "3.12"}):
            first = builder.gate_fingerprint(snapshot, env, {"model.onnx": "1" * 64})
            second = builder.gate_fingerprint(snapshot, env, {"model.onnx": "1" * 64})
        self.assertEqual(first["fingerprint"], second["fingerprint"])
        self.assertIn("gradleWrapper", first["inputs"])
        self.assertIn("environment", first["inputs"])


if __name__ == "__main__":
    unittest.main()

