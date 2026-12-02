import hashlib
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

import ci_pipeline
from verify_windows_receipts import REQUIRED


def digest(data):
    return hashlib.sha256(data).hexdigest()


def make_apk(path, source_version=None):
    manifest = b"fixture compiled source manifest\n"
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
        path.write_text("jobs:\n  build-freeze: {}\n  linux: {}\n  verified: {}\n", encoding="utf-8")
        return path

    def final_inputs(self, package_change=None, needs_result="success"):
        producer, producer_path, zip_path, build_path, build, manifest_sha = self.windows_build()
        package = self.contract_receipt("package.json", "Package", zip_path, producer, manifest_sha,
                                        **(package_change or {}))
        interactive = self.contract_receipt("interactive.json", "Interactive", zip_path, producer, manifest_sha)
        needs = self.root / "needs.json"
        needs.write_text(json.dumps({"build-freeze": {"result": "success"},
                                     "linux": {"result": needs_result}}), encoding="utf-8")
        return {"producer_receipt": producer_path, "build_receipt": build_path,
                "zip_path": zip_path, "package_receipt": package,
                "interactive_receipt": interactive, "needs_path": needs}

    def final(self, values):
        return ci_pipeline.final_verify(
            workflow_path=self.workflow(), current_job="verified",
            output=self.root / "verified.json", identity=self.identity, **values)

    def test_final_gate_requires_every_job_and_verified_package(self):
        result = self.final(self.final_inputs())
        self.assertEqual(result["verified"]["packageSha256"], ci_pipeline.sha(self.root / "candidate.zip"))
        self.assertTrue((self.root / "verified.json").is_file())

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
        uploads = {step.get("with", {}).get("name") for step in self.jobs["build-freeze"]["steps"]
                   if step.get("uses", "").startswith("actions/upload-artifact")}
        self.assertTrue({"ci-producer-receipt", "verification-inputs", "android-ui-test-apks"} <= uploads)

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

    def test_android_and_card_performance_are_gated_and_archived(self):
        android = self.jobs["android-webview"]["steps"]
        emulator = next(step for step in android if "android-emulator-runner@" in step.get("uses", ""))
        self.assertIn("tests/platform/android/startup/run.mjs", emulator["with"]["script"])
        self.assertIn("tests/platform/android/startup/budgets.test.mjs", self.runs(self.jobs["android-webview"]))
        uploads = [step for step in android if step.get("with", {}).get("name") == "android-ui-evidence"]
        self.assertEqual(uploads[0].get("if"), "always()")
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

    def test_final_gate_requires_the_complete_union_and_verified_receipts(self):
        self.assertEqual(self.workflow.get("permissions"), {"contents": "read"})
        self.assertEqual(self.needs(self.jobs["verified"]), set(self.jobs) - {"verified"})
        text = self.runs(self.jobs["verified"])
        self.assertIn("ci_pipeline.py final", text)
        self.assertNotRegex(text.lower(), r"gh release|publish|promote")
        for job in self.jobs.values():
            self.assertNotRegex(self.runs(job).lower(), r"gh release|promote")


if __name__ == "__main__":
    unittest.main()
