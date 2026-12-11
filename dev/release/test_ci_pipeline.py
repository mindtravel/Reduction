import hashlib
import json
from pathlib import Path
import re
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

import ci_pipeline
import source_archive
from verify_windows_receipts import REQUIRED


def digest(data):
    return hashlib.sha256(data).hexdigest()


def make_apk(path, source_version=None, manifest=None):
    manifest = manifest or b"fixture compiled source manifest\n"
    version = source_version or digest(manifest)
    with ZipFile(path, "w") as archive:
        archive.writestr("reduction-source-version.txt", version)
        archive.writestr("reduction-source-manifest.txt", manifest)
    return version


def make_windows_zip(path, source_version, release_id="1.2.3-" + "a" * 32):
    raw = json.dumps({"schema": 2, "sourceVersion": source_version, "releaseId": release_id}).encode()
    with ZipFile(path, "w") as archive:
        archive.writestr("bundle/release-manifest.json", raw)
    return digest(raw)


class CIPipelineFixture(unittest.TestCase):
    identity = {"runId": "100", "runAttempt": 2, "commit": "c" * 40, "repository": "owner/repo"}

    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.inputs = self.root / "verification-inputs"
        self.inputs.mkdir()
        self.debug = self.root / "debug.apk"
        self.test_apk = self.root / "androidTest.apk"

    def producer_inputs(self, source=b"frozen source\n", desktop=b"frozen desktop\n"):
        version = make_apk(self.debug)
        make_apk(self.test_apk)
        source, desktop = source, desktop
        (self.inputs / "source.tar").write_bytes(source)
        (self.inputs / "desktop.tar").write_bytes(desktop)
        receipt = {"schema": 1, "sourceVersion": version,
                   "source.tar": digest(source), "desktop.tar": digest(desktop)}
        (self.inputs / "inputs.json").write_text(json.dumps(receipt), encoding="utf-8")
        output = self.root / "ci-receipt.json"
        return ci_pipeline.write_producer_receipt(
            self.inputs, self.debug, self.test_apk, output, identity=self.identity), output

    def windows_build(self):
        producer, producer_path = self.producer_inputs()
        zip_path = self.root / "candidate.zip"
        manifest_sha = make_windows_zip(zip_path, producer["sourceVersion"])
        receipt_path = self.root / "windows-build.json"
        receipt = ci_pipeline.write_windows_receipt(producer_path, zip_path, receipt_path,
                                                    identity=self.identity)
        return producer, producer_path, zip_path, receipt_path, receipt, manifest_sha

    def contract_receipt(self, name, suite, zip_path, producer, manifest_sha, **changes):
        value = {
            "schema": 1, "suite": suite, "checks": sorted(REQUIRED[suite]),
            "packageSha256": ci_pipeline.sha(zip_path), "manifestSha256": manifest_sha,
            "sourceVersion": producer["sourceVersion"], "releaseId": "1.2.3-" + "a" * 32,
        }
        value.update(changes)
        path = self.root / name
        path.write_text(json.dumps(value), encoding="utf-8")
        return path


class ProducerConsumerTest(CIPipelineFixture):
    def test_producer_marks_the_release_apk_unsigned_and_binds_its_source(self):
        producer, _ = self.producer_inputs()
        release = self.root / "android-release-unsigned.apk"
        make_apk(release, source_version=producer["sourceVersion"])
        output = self.root / "ci-receipt.json"
        value = ci_pipeline.write_producer_receipt(
            self.inputs, self.debug, self.test_apk, output, identity=self.identity, release_apk=release)
        self.assertIs(value["artifacts"]["android-release.apk"]["signed"], False)
        ci_pipeline.verify_consumer(output, {"android-release.apk": release}, identity=self.identity)
        other = self.root / "other-release.apk"
        make_apk(other, manifest=b"another release source\n")
        with self.assertRaisesRegex(ValueError, "Release APK was compiled from a different source"):
            ci_pipeline.write_producer_receipt(
                self.inputs, self.debug, self.test_apk, self.root / "other-receipt.json",
                identity=self.identity, release_apk=other)

    def test_producer_binds_run_and_all_consumed_digests(self):
        producer, receipt = self.producer_inputs()
        self.assertEqual(producer["sourceVersion"], json.loads((self.inputs / "inputs.json").read_text())["sourceVersion"])
        self.assertEqual(set(producer["artifacts"]), {"source.tar", "desktop.tar", "inputs.json",
                                                     "debug.apk", "androidTest.apk"})
        ci_pipeline.verify_consumer(receipt, {
            "source.tar": self.inputs / "source.tar",
            "desktop.tar": self.inputs / "desktop.tar",
            "inputs.json": self.inputs / "inputs.json",
            "debug.apk": self.debug,
            "androidTest.apk": self.test_apk,
        }, identity=self.identity)

    def test_replaced_missing_and_cross_run_artifacts_are_rejected(self):
        _, receipt = self.producer_inputs()
        replaced = self.root / "replaced.tar"
        replaced.write_bytes(b"replaced source\n")
        with self.assertRaisesRegex(ValueError, "Sealed input differs"):
            ci_pipeline.verify_consumer(receipt, {"source.tar": replaced}, identity=self.identity)
        (self.inputs / "source.tar").unlink()
        with self.assertRaisesRegex(ValueError, "Missing sealed file"):
            ci_pipeline.verify_consumer(receipt, {"source.tar": self.inputs / "source.tar"},
                                        identity=self.identity)
        for change, message in (({"runId": "101"}, "runId differs"),
                                ({"runAttempt": 1}, "runAttempt differs"),
                                ({"commit": "d" * 40}, "commit differs"),
                                ({"repository": "other/repo"}, "repository differs")):
            with self.subTest(change=change):
                with self.assertRaisesRegex(ValueError, message):
                    ci_pipeline.verify_consumer(receipt, {}, identity={**self.identity, **change})

    def test_debug_apk_from_another_source_cannot_use_the_sealed_receipt(self):
        _, receipt = self.producer_inputs()
        value = json.loads(receipt.read_text())
        value["sourceVersion"] = "f" * 64
        receipt.write_text(json.dumps(value), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Debug APK source differs"):
            ci_pipeline.verify_consumer(receipt, {"debug.apk": self.debug}, identity=self.identity)
        other = self.root / "other.apk"
        make_apk(other, source_version="e" * 64)
        with self.assertRaisesRegex(ValueError, "Sealed input differs"):
            ci_pipeline.verify_consumer(receipt, {"debug.apk": other}, identity=self.identity)


class WindowsReceiptTest(CIPipelineFixture):
    def test_windows_build_and_contracts_bind_the_same_final_zip(self):
        producer, producer_path, zip_path, build_path, build, manifest_sha = self.windows_build()
        ci_pipeline.verify_windows_zip(build_path, zip_path, producer_path, identity=self.identity)
        package = self.contract_receipt("package.json", "Package", zip_path, producer, manifest_sha)
        interactive = self.contract_receipt("interactive.json", "Interactive", zip_path, producer, manifest_sha)
        ci_pipeline.verify_contract_receipt(package, "Package", zip_path, build_path, producer_path,
                                           identity=self.identity)
        ci_pipeline.verify_contract_receipt(interactive, "Interactive", zip_path, build_path, producer_path,
                                            identity=self.identity)

    def test_replaced_zip_or_different_source_zip_is_rejected(self):
        _, producer_path, zip_path, build_path, _, _ = self.windows_build()
        zip_path.write_bytes(b"replaced ZIP")
        with self.assertRaisesRegex(ValueError, "Windows ZIP differs"):
            ci_pipeline.verify_windows_zip(build_path, zip_path, producer_path, identity=self.identity)

        other = self.root / "other.zip"
        make_windows_zip(other, "f" * 64)
        with self.assertRaisesRegex(ValueError, "source differs"):
            ci_pipeline.write_windows_receipt(producer_path, other, self.root / "other-build.json",
                                              identity=self.identity)

    def test_contract_receipts_reject_missing_checks_wrong_zip_or_other_source(self):
        producer, producer_path, zip_path, build_path, _, manifest_sha = self.windows_build()
        cases = {
            "missing check": ({"checks": []}, "Incomplete"),
            "different ZIP": ({"packageSha256": "0" * 64}, "different Windows ZIP"),
            "different source": ({"sourceVersion": "f" * 64}, "different source"),
            "different manifest": ({"manifestSha256": "0" * 64}, "different manifest"),
            "different release": ({"releaseId": "9.9.9-" + "b" * 32}, "different release"),
        }
        for name, (change, message) in cases.items():
            with self.subTest(name=name):
                path = self.contract_receipt("case.json", "Package", zip_path, producer, manifest_sha, **change)
                with self.assertRaisesRegex(ValueError, message):
                    ci_pipeline.verify_contract_receipt(path, "Package", zip_path, build_path, producer_path,
                                                        identity=self.identity)


class FinalGateTest(CIPipelineFixture):
    def workflow(self):
        path = self.root / "verify-release.yml"
        path.write_text("jobs:\n  build-freeze: {}\n  linux: {}\n"
                        "  optional-cache: {}\n  verified:\n    needs: [build-freeze, linux]\n",
                        encoding="utf-8")
        return path

    def final_inputs(self, package_change=None, needs_result="success"):
        producer, producer_path, zip_path, build_path, build, manifest_sha = self.windows_build()
        package = self.contract_receipt("package.json", "Package", zip_path, producer, manifest_sha,
                                        **(package_change or {}))
        interactive = self.contract_receipt("interactive.json", "Interactive", zip_path, producer, manifest_sha)
        release_apk = self.root / "android-release.apk"
        make_apk(release_apk, source_version=producer["sourceVersion"])
        needs = self.root / "needs.json"
        needs.write_text(json.dumps({"build-freeze": {"result": "success"},
                                     "linux": {"result": needs_result}}), encoding="utf-8")
        return {"producer_receipt": producer_path, "build_receipt": build_path,
                "zip_path": zip_path, "package_receipt": package,
                "interactive_receipt": interactive, "needs_path": needs,
                "release_apk": release_apk, "receipt_output": self.root / "release-receipt.json"}

    def final(self, values):
        return ci_pipeline.final_verify(
            workflow_path=self.workflow(), current_job="verified",
            output=self.root / "verified.json", identity=self.identity, **values)

    def test_final_gate_requires_every_required_job_and_verified_package(self):
        result = self.final(self.final_inputs())
        self.assertEqual(result["verified"]["packageSha256"], ci_pipeline.sha(self.root / "candidate.zip"))
        self.assertTrue((self.root / "verified.json").is_file())
        receipt = json.loads((self.root / "release-receipt.json").read_text())
        self.assertEqual(receipt["kind"], "reduction-ci-verified")
        self.assertEqual(receipt["commit"], self.identity["commit"])
        self.assertEqual(receipt["sourceVersion"], result["verified"]["sourceVersion"])
        self.assertEqual(set(receipt["artifacts"]), {"candidate.zip", "android-release.apk"})
        self.assertIs(receipt["artifacts"]["android-release.apk"]["signed"], False)
        self.assertEqual(receipt["artifacts"]["candidate.zip"]["sha256"],
                         ci_pipeline.sha(self.root / "candidate.zip"))
        self.assertEqual(receipt["jobs"], {"build-freeze": "success", "linux": "success"})
        # The optional cache job is absent from needs and is never part of the gate.
        self.assertNotIn("optional-cache", receipt["jobs"])

    def test_missing_failed_or_cancelled_jobs_cannot_pass(self):
        for result, message in (("cancelled", "Unsuccessful"), ("failure", "Unsuccessful"),
                                ("skipped", "Unsuccessful")):
            with self.subTest(result=result):
                with self.assertRaisesRegex(ValueError, message):
                    self.final(self.final_inputs(needs_result=result))
        values = self.final_inputs()
        values["needs_path"].write_text(json.dumps({"build-freeze": {"result": "success"}}), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Missing from verified.needs: linux"):
            self.final(values)

    def test_receipt_requires_the_release_apk_from_the_same_source(self):
        values = self.final_inputs()
        values["release_apk"].unlink()
        with self.assertRaisesRegex(ValueError, "Missing release artifact"):
            self.final(values)
        values = self.final_inputs()
        make_apk(values["release_apk"], manifest=b"another compiled source\n")
        with self.assertRaisesRegex(ValueError, "Release APK was compiled from a different source"):
            self.final(values)

    def test_uploaded_but_unverified_package_cannot_satisfy_the_final_gate(self):
        with self.assertRaisesRegex(ValueError, "Incomplete Package"):
            self.final(self.final_inputs(package_change={"checks": []}))
        values = self.final_inputs()
        values["package_receipt"].unlink()
        with self.assertRaises(FileNotFoundError):
            self.final(values)

    def test_replaced_zip_cannot_satisfy_the_final_gate(self):
        values = self.final_inputs()
        values["zip_path"].write_bytes(b"replaced final ZIP")
        with self.assertRaisesRegex(ValueError, "Windows ZIP differs"):
            self.final(values)

    def test_workflow_without_declared_needs_still_requires_every_job(self):
        path = self.root / "legacy.yml"
        path.write_text("jobs:\n  build-freeze: {}\n  linux: {}\n  verified: {}\n", encoding="utf-8")
        workflow = ci_pipeline.load_workflow(path)
        self.assertEqual(ci_pipeline.expected_jobs(workflow, "verified"), ["build-freeze", "linux"])


class WorkflowStructureTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.path = Path(__file__).resolve().parents[2] / ".github/workflows/verify-release.yml"
        cls.workflow = ci_pipeline.load_workflow(cls.path)
        cls.jobs = cls.workflow["jobs"]

    @staticmethod
    def needs(job):
        value = job.get("needs", [])
        return {value} if isinstance(value, str) else set(value)

    @classmethod
    def runs(cls, job):
        return "\n".join(str(step.get("run", "")) for step in job.get("steps", []))

    def test_compile_freeze_is_a_producer_not_a_behavior_gate(self):
        self.assertIn("build-freeze", self.jobs)
        text = self.runs(self.jobs["build-freeze"])
        self.assertNotIn("verifyRelease", text)
        self.assertIn(":compileCiInputs", text)
        self.assertIn("-PupdateManifestUrl=", text)
        self.assertIn(":compileCiDebugInputs", text)
        self.assertIn("source_archive.py", text)
        self.assertIn("--release-apk dist/android-release/android-release.apk", text)
        uploads = {step.get("with", {}).get("name") for step in self.jobs["build-freeze"]["steps"]
                   if step.get("uses", "").startswith("actions/upload-artifact")}
        self.assertTrue({"ci-producer-receipt", "verification-inputs", "android-ui-test-apks"} <= uploads)

    def test_compile_prepares_the_speech_dependency_like_the_producer(self):
        compile_text = self.runs(self.jobs["compile"])
        producer_text = self.runs(self.jobs["build-freeze"])
        self.assertIn("dev/build/models/fetch-models.sh", compile_text)
        for component in ('platforms;android-35', 'build-tools;35.0.0'):
            with self.subTest(component=component):
                self.assertIn(component, compile_text)
                self.assertIn(component, producer_text)
        cache_steps = [step for step in self.jobs["compile"]["steps"]
                       if str(step.get("uses", "")).startswith("actions/cache")]
        producer_cache_steps = [step for step in self.jobs["build-freeze"]["steps"]
                                if str(step.get("uses", "")).startswith("actions/cache")]
        self.assertEqual(cache_steps, producer_cache_steps)

    def test_ui_jobs_build_the_superagent_panel_before_web_assets(self):
        for name in ("ui-interactions", "ui"):
            with self.subTest(name=name):
                steps = self.jobs[name]["steps"]
                names = [step.get("name") for step in steps]
                bundle = next(step for step in steps if step.get("name") == "Bundle the SuperAgent panel")
                self.assertIn(":plugin:harness:superagent:panel:bundle", bundle["run"])
                self.assertLess(names.index("Bundle the SuperAgent panel"),
                                names.index("Assemble shared Web assets"))
                self.assertTrue(any(step.get("uses") == "actions/setup-java@v4" for step in steps))
                self.assertTrue(any(step.get("uses") == "gradle/actions/setup-gradle@v4" for step in steps))
        windows = next(step for step in self.jobs["ui-interactions"]["steps"]
                       if step.get("name") == "Bundle the SuperAgent panel")
        self.assertEqual(windows.get("shell"), "pwsh")
        self.assertIn("./gradlew.bat", windows["run"])
        linux = next(step for step in self.jobs["ui"]["steps"]
                     if step.get("name") == "Bundle the SuperAgent panel")
        self.assertIn("bash gradlew", linux["run"])

    def test_every_required_consumer_needs_the_same_producer(self):
        for name in ("linux", "android-webview", "android-update", "windows-build"):
            with self.subTest(name=name):
                self.assertIn("build-freeze", self.needs(self.jobs[name]))
        windows_text = self.runs(self.jobs["windows-build"])
        self.assertIn("source.tar", windows_text)
        self.assertIn("desktop.tar", windows_text)
        webview_text = self.runs(self.jobs["android-webview"])
        self.assertIn("debug.apk", webview_text)
        self.assertIn("androidTest.apk", webview_text)

    def test_performance_observations_stay_off_the_blocking_gate(self):
        android = self.jobs["android-webview"]["steps"]
        emulator = next(step for step in android if "android-emulator-runner@" in step.get("uses", ""))
        self.assertIn("tests/platform/android/startup/run.mjs", emulator["with"]["script"])
        self.assertIn("tests/platform/android/startup/budgets.test.mjs", self.runs(self.jobs["android-webview"]))
        uploads = [step for step in android if step.get("with", {}).get("name") == "android-ui-evidence"]
        self.assertEqual(uploads[0].get("if"), "always()")
        required_text = "\n".join(self.runs(self.jobs[name]) for name in self.needs(self.jobs["verified"]))
        # Wall-clock performance tasks may still exist, but they must not gate a release.
        self.assertNotIn("desktopStartupPerformance", required_text)
        self.assertNotIn("performance.test.mjs", required_text)
        card = next(step for step in self.jobs["linux"]["steps"] if step.get("with", {}).get("name") == "card-contracts")
        self.assertIn("card-suite/table-performance.json", card["with"]["path"])
        self.assertEqual(card.get("if"), "always()")

    def test_windows_package_and_interactive_are_siblings_on_the_same_zip(self):
        self.assertIn("windows-build", self.needs(self.jobs["windows-package"]))
        self.assertIn("windows-build", self.needs(self.jobs["windows-interactive"]))
        self.assertNotIn("windows-interactive", self.needs(self.jobs["windows-package"]))
        self.assertNotIn("windows-package", self.needs(self.jobs["windows-interactive"]))
        for name, suite in (("windows-package", "Package"), ("windows-interactive", "Interactive")):
            with self.subTest(name=name):
                text = self.runs(self.jobs[name])
                self.assertIn("windows-contracts.ps1", text)
                self.assertIn("-Suite " + suite, text)
                self.assertIn("windows-contract", text)

    def test_card_lifecycle_and_standalone_have_one_workflow_owner(self):
        self.assertNotIn("card", self.jobs)
        all_text = "\n".join(self.runs(job) for job in self.jobs.values())
        self.assertNotIn("standaloneCheck", all_text)
        self.assertNotIn("cardLifecycleCheck", all_text)
        # verifyRelease is still the canonical owner; Linux uploads its real XML and observations.
        self.assertIn(":verifyRelease", self.runs(self.jobs["linux"]))
        for artifact in ("card-contracts", "card-export-lifecycle"):
            self.assertTrue(any(step.get("with", {}).get("name") == artifact
                                for step in self.jobs["linux"]["steps"]))

    def test_workflow_runs_on_task_and_release_pushes_with_concurrency(self):
        triggers = self.workflow.get("on", self.workflow.get(True))
        push = triggers["push"]["branches"]
        self.assertIn("main", push)
        self.assertIn("task/**", push)
        self.assertIn("release/**", push)
        self.assertEqual(triggers["pull_request"]["branches"], ["main"])
        concurrency = self.workflow["concurrency"]
        self.assertIn("github.ref", concurrency["group"])
        self.assertTrue(concurrency["cancel-in-progress"])

    def test_no_live_model_or_foreign_download_in_a_required_job(self):
        required_text = "\n".join(self.runs(self.jobs[name]) for name in self.needs(self.jobs["verified"]))
        self.assertNotRegex(required_text, r"DEEPSEEK_API_KEY|REDUCTION_TEST_DEEPSEEK_AUTH_FILE")
        self.assertNotIn("runSuperAgentDeepSeekConcurrency", required_text)
        self.assertNotIn("frippery.org", required_text)
        # Caddy is fetched from GitHub, which the gate may use; the copied lock checksum stays.
        self.assertIn("github.com/caddyserver/caddy", required_text)
        self.assertIn("workspace-shell.lock", self.runs(self.jobs["windows-shell-cache"]))
        self.assertIn("git-shell.lock", self.runs(self.jobs["windows-shell-cache"]))
        self.assertNotIn("windows-shell-cache", self.needs(self.jobs["verified"]))

    def test_windows_shell_cache_is_keyed_on_the_lock_and_exported(self):
        cache = self.jobs["windows-shell-cache"]
        cache_step = next(step for step in cache["steps"]
                          if step.get("uses") == "actions/cache@v4")
        key = cache_step["with"]["key"]
        self.assertIn("hashFiles('platform/windows/workspace-shell.lock', 'platform/windows/git-shell.lock')", key)
        download = self.runs(cache)
        self.assertIn("workspace-shell.lock", download)
        self.assertIn("git-shell.lock", download)
        self.assertIn("sha256", download)
        self.assertIn("build-inputs", download)
        self.assertIn("release", download)
        self.assertIn("download", download)
        self.assertIn("REDUCTION_WINDOWS_SHELL_CACHE", download)
        self.assertNotIn("frippery.org", download)
        download_step = next(step for step in cache["steps"]
                             if step.get("name") == "Download the pinned workspace shell")
        self.assertEqual(download_step.get("env", {}).get("GH_TOKEN"), "${{ github.token }}")

        build_steps = self.jobs["windows-build"]["steps"]
        restore = next(step for step in build_steps
                       if step.get("uses") == "actions/cache/restore@v4")
        self.assertEqual(restore["with"]["key"], key)
        self.assertTrue(restore["with"]["fail-on-cache-miss"])
        exported = "\n".join(str(step.get("run", "")) for step in build_steps
                             if re.search(r"REDUCTION_WINDOWS_SHELL_CACHE", str(step.get("run", ""))))
        self.assertIn("REDUCTION_WINDOWS_SHELL_CACHE", exported)
        self.assertIn("workspace-shell.lock", exported)
        self.assertIn("git-shell.lock", exported)

    def test_release_host_artifacts_publish_checksums_and_a_receipt(self):
        def uploads(name):
            return [step for step in self.jobs[name]["steps"]
                    if step.get("uses", "").startswith("actions/upload-artifact")]

        producer_paths = "\n".join(str(step.get("with", {}).get("path", ""))
                                   for step in uploads("build-freeze"))
        self.assertIn("dist/android-release", producer_paths)
        self.assertIn("SHA256SUMS.txt", self.runs(self.jobs["build-freeze"]))
        staging = next(step for step in self.jobs["build-freeze"]["steps"]
                       if step.get("name") == "Stage the unsigned release APK with its checksum")["run"]
        self.assertIn("android-release-unsigned.apk", staging)
        self.assertIn("android-release.apk", staging)
        self.assertIn("Both signed and unsigned release APKs exist", staging)

        candidate_paths = "\n".join(str(step.get("with", {}).get("path", ""))
                                    for step in uploads("windows-build"))
        self.assertIn("candidate/SHA256SUMS.txt", candidate_paths)
        self.assertIn("SHA256SUMS.txt", self.runs(self.jobs["windows-build"]))

        final = self.runs(self.jobs["verified"])
        self.assertIn("--release-apk release/android-release.apk", final)
        self.assertIn("--receipt evidence/release-receipt.json", final)
        receipt_uploads = [step for step in uploads("verified")
                           if step.get("with", {}).get("name") == "release-receipt"]
        self.assertEqual(receipt_uploads[0]["with"]["path"], "evidence/release-receipt.json")

    def test_optional_jobs_can_not_satisfy_the_final_gate(self):
        self.assertEqual(self.workflow.get("permissions"), {"contents": "read"})
        required = self.needs(self.jobs["verified"])
        self.assertNotIn("verified", required)
        self.assertNotIn("windows-shell-cache", required)
        self.assertTrue(required <= set(self.jobs))
        text = self.runs(self.jobs["verified"])
        self.assertIn("ci_pipeline.py final", text)
        self.assertIn("--release-apk", text)
        self.assertIn("--receipt", text)
        self.assertNotRegex(text.lower(), r"gh release|publish|promote")
        for job in self.jobs.values():
            self.assertNotRegex(self.runs(job).lower(), r"gh release|promote")

    def test_every_named_gradle_task_script_and_npm_script_exists(self):
        repo = self.path.parents[2]
        gradle_tasks = set()
        # Source files only: in a checkout this comes from the index, and in the frozen
        # snapshot from the same selection applied by walking the extracted archive.
        tracked = source_archive.source_paths(repo)
        for name in tracked:
            if not name.endswith((".gradle.kts", ".gradle")):
                continue
            build = repo / name
            if Path(name).parts[0] == "archive" or not build.is_file():
                continue
            text = build.read_text(encoding="utf-8")
            gradle_tasks.update(re.findall(r'tasks\.register(?:<[^>]+>)?\("([^"]+)"\)', text))
            gradle_tasks.update(re.findall(r"(?:val|var)\s+(\w+)\s+by\s+tasks\.registering", text))

        package = json.loads((repo / "dev/checks/package.json").read_text(encoding="utf-8"))
        npm_scripts = set(package["scripts"])
        generated = ("dist/", "candidate/", "evidence/", "sealed/", "inputs/", "release/", "apks/")

        def source_path(token):
            return not (token.startswith(generated) or "/build/" in token
                        or token.startswith("build/") or "${{" in token or "*" in token)

        file_pattern = re.compile(
            r"(?<![\w$./-])((?:\./)?(?:[\w.-]+/)+[\w.-]+\.(?:mjs|cjs|js|py|ps1|sh|json|txt|yml|yaml|kts|gradle|properties|lock))"
            r"(?![\w.-])")
        task_pattern = re.compile(r'(?<![:\w]):([A-Za-z][\w:.-]+)')

        failures = []
        for job_name, job in self.jobs.items():
            text = self.runs(job)
            for name in re.findall(r"npm run ([\w:@.-]+)", text):
                if name not in npm_scripts:
                    failures.append(f"{job_name}: npm script {name!r} is missing")
            for token in task_pattern.findall(text):
                task = token.split(":")[-1]
                if task not in gradle_tasks:
                    failures.append(f"{job_name}: gradle task {task!r} is not registered")
            for token in file_pattern.findall(text):
                if source_path(token) and not (repo / token).exists():
                    failures.append(f"{job_name}: {token!r} is missing")
            for step in job.get("steps", []):
                path = step.get("with", {}).get("path")
                if not isinstance(path, str):
                    continue
                for token in file_pattern.findall(path):
                    if source_path(token) and not (repo / token).exists():
                        failures.append(f"{job_name}: uploaded path {token!r} is missing")
        self.assertEqual(failures, [])


if __name__ == "__main__":
    unittest.main()
