"""Local publication contracts. All state, network and build effects belong to fixtures."""
import fcntl
import hashlib
import json
import os
import subprocess
import shutil
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import android_publish as publisher


class PublishContractTest(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name) / "project"
        self.state = Path(folder.name) / "state"
        self.active = self.state / "transaction.json"
        self.enter_patch(patch.multiple(publisher, ROOT=self.root, DIST=self.root / "dist",
                                        STATE=self.state, ACTIVE=self.active))
        transport = self.enter_patch(patch.object(publisher, "Transport")).return_value
        self.transport = transport
        transport.manifest_url = "https://example.invalid/channel/manifest.json"
        self.raw = b"published fixture"
        transport.manifest.return_value = self.raw, {"versionName": "1.2.3", "versionCode": 123}
        self.finish = self.enter_patch(patch.object(publisher, "finish"))
        self.verify_seal = self.enter_patch(patch.object(publisher, "verify_windows_seal"))

    def enter_patch(self, patcher):
        self.addCleanup(patcher.stop)
        return patcher.start()

    def transaction(self, **overrides):
        tx = dict(target="1.2.3", request="patch", project=str(self.root),
                  channel=self.transport.manifest_url, candidate=hashlib.sha256(self.raw).hexdigest(),
                  dist=str(publisher.DIST.resolve()), session="a"*32, code=123, verification="b"*64)
        publisher.save(self.active, {**tx, **overrides})
        return self.active.read_bytes()

    def test_foreign_checkout_or_channel_cannot_finalize_a_live_version(self):
        for overrides in ({"project": str(self.root.parent / "other")}, {"channel": "another-channel"}):
            with self.subTest(overrides=overrides):
                before = self.transaction(**overrides)
                with self.assertRaisesRegex(ValueError, "another project or channel"):
                    publisher.publish("resume")
                self.assertEqual(self.active.read_bytes(), before)
                self.finish.assert_not_called()

    def test_old_transaction_layout_is_rejected_without_mutation(self):
        self.transaction()
        old = publisher.read(self.active)
        old.pop("dist")
        publisher.save(self.active, old)
        before = self.active.read_bytes()
        with self.assertRaisesRegex(ValueError, "another artifact directory"):
            publisher.publish("resume")
        self.assertEqual(self.active.read_bytes(), before)
        self.transport.upload.assert_not_called()

    def test_pre_verification_schema_can_finish_its_matching_live_release(self):
        self.transaction()
        tx = publisher.read(self.active)
        tx.pop("verification")
        tx.pop("dist")
        publisher.save(self.active, tx)
        publisher.publish("resume")
        self.finish.assert_called_once()
        self.verify_seal.assert_not_called()
        self.transport.upload.assert_not_called()
        self.assertFalse(self.active.exists())

    def test_sealed_candidate_without_windows_evidence_is_rejected(self):
        before = self.transaction(verification=None)
        with self.assertRaisesRegex(ValueError, "no sealed Windows verification"):
            publisher.publish("resume")
        self.assertEqual(self.active.read_bytes(), before)
        self.transport.upload.assert_not_called()

    def test_unsealed_or_different_candidate_cannot_claim_a_published_version(self):
        for candidate in (None, "wrong-hash"):
            with self.subTest(candidate=candidate):
                before = self.transaction(candidate=candidate)
                with self.assertRaisesRegex(ValueError, "different assets"):
                    publisher.publish("resume")
                self.assertEqual(self.active.read_bytes(), before)
                self.finish.assert_not_called()

    def test_owner_keeps_transaction_on_failure_and_can_retry_after_cutover(self):
        before = self.transaction()
        self.finish.side_effect = [ValueError("verification interrupted"), None]
        with self.assertRaisesRegex(ValueError, "verification interrupted"):
            publisher.publish("resume")
        self.assertEqual(self.active.read_bytes(), before)
        publisher.publish("resume")
        self.assertFalse(self.active.exists())
        self.assertEqual(self.finish.call_count, 2)

    def test_published_legacy_receipt_recovers_with_its_original_gate_set(self):
        from verify_windows_receipts import verify_windows_seal
        stage = publisher.DIST / ".android-release" / ("v1.2.3-123-" + "a" * 32)
        stage.mkdir(parents=True)
        apk = stage / "Reduction-v1.2.3.apk"
        with ZipFile(apk, "w") as archive:
            archive.writestr("reduction-source-version.txt", "c" * 64)
        original_checks = ["BUILD01", "INSTALL01", "INSTALL02", "LIBRARY01", "GESTURE01",
                           "CAPTURE01", "CARD01", "SHELL01", "REPLY01"]
        receipt = stage / "verification.json"
        publisher.save(receipt, dict(schema=1, mode="local-windows-contracts", apkSha256=publisher.sha(apk),
                                     sourceVersion="c" * 64, checks=original_checks))
        before = receipt.read_bytes()
        self.transaction(verification=publisher.sha(receipt))
        with patch.object(publisher, "verify_windows_seal", verify_windows_seal):
            publisher.publish("resume")
        self.assertEqual(receipt.read_bytes(), before)
        self.assertFalse(self.active.exists())
        self.transport.upload.assert_not_called()
        self.finish.assert_called_once()

    def test_ordinary_frontend_and_cli_cannot_create_an_external_release(self):
        for args in ([], ["patch"], ["minor"], ["major"], ["1.2.4"], ["request", "1.2.4"]):
            with self.subTest(args=args), patch.object(sys, "argv", ["publish", *args]):
                with self.assertRaisesRegex(ValueError, "approved beta/stable"):
                    publisher.main()
        self.assertFalse(self.active.exists())
        self.assertFalse((publisher.DIST/".android-release/owner.json").exists())
        self.transport.manifest.assert_not_called()
        self.transport.upload.assert_not_called()

    def test_pre_cutover_seal_survives_until_approved_promotion_is_live(self):
        candidate = b"candidate already sealed before migration"
        candidate_hash = hashlib.sha256(candidate).hexdigest()
        original = self.transaction(target="1.2.4", session="a"*32, candidate=candidate_hash, code=124)
        owner = publisher.DIST/".android-release/owner.json"
        publisher.claim_dist(owner, publisher.read(self.active), self.transport.manifest_url)
        saved_owner = owner.read_bytes()
        with self.assertRaisesRegex(ValueError, "not been published"):
            publisher.publish("resume")
        self.assertEqual(self.active.read_bytes(), original)
        self.assertEqual(owner.read_bytes(), saved_owner)
        self.transport.upload.assert_not_called()
        self.finish.assert_not_called()
        self.transport.manifest.return_value = candidate, dict(versionName="1.2.4", versionCode=124)
        publisher.publish("resume")
        self.assertFalse(self.active.exists())
        self.assertFalse(owner.exists())
        self.transport.upload.assert_not_called()

    def test_old_request_never_creates_a_new_transaction_when_consumed(self):
        pending = self.state/"request.json"
        with patch.object(publisher, "PENDING", pending), patch.object(sys, "argv", ["publish", "consume"]):
            publisher.main()
            publisher.save(pending, {"project":str(self.root), "version":"1.2.4"})
            before = pending.read_bytes()
            with self.assertRaisesRegex(ValueError, "approved promotion"):
                publisher.main()
            self.assertEqual(pending.read_bytes(), before)
            self.assertFalse(self.active.exists())
            self.transport.manifest.assert_not_called()
            self.transport.upload.assert_not_called()

    def test_different_state_cannot_recover_existing_owner_or_change_stage(self):
        original = self.transaction()
        owner = publisher.DIST/".android-release/owner.json"
        publisher.claim_dist(owner, publisher.read(self.active), self.transport.manifest_url)
        receipt = owner.read_bytes()
        other = self.state.parent/"other"
        with patch.multiple(publisher, STATE=other, ACTIVE=other/"transaction.json"):
            with self.assertRaisesRegex(ValueError, "original state"):
                publisher.publish("resume")
        self.assertEqual(self.active.read_bytes(), original)
        self.assertEqual(owner.read_bytes(), receipt)
        self.transport.manifest.assert_not_called()
        self.transport.upload.assert_not_called()

    def test_verified_owner_can_complete_interrupted_receipt_cleanup(self):
        self.transaction()
        owner = publisher.DIST/".android-release/owner.json"
        publisher.claim_dist(owner,publisher.read(self.active),self.transport.manifest_url)
        self.active.unlink()
        with patch.object(publisher,"LAST",self.state/"last.json"):
            with self.assertRaisesRegex(ValueError,"before verification"):
                publisher.publish("resume")
            self.assertTrue(owner.is_file())
            publisher.save(publisher.LAST,{"verified":True,"manifestSha256":hashlib.sha256(self.raw).hexdigest()})
            publisher.save(publisher.DIST/"manifest.json",self.raw)
            publisher.publish("resume")
        self.assertFalse(owner.exists())

    def test_build_entry_preserves_public_apk_and_serializes_with_publisher(self):
        root, dist = self.root, publisher.DIST
        (root/"dev/build").mkdir(parents=True)
        repo = Path(__file__).resolve().parents[2]
        entry = root / "scripts/build-android.sh"
        entry.parent.mkdir()
        shutil.copyfile(repo / "scripts/build-android.sh", entry)
        shutil.copyfile(repo/"dev/build/env.sh",root/"dev/build/env.sh")
        fake = root/"fixture-gradle"
        fake.write_text("#!/bin/sh\nset -eu\ntest ! -e /proc/self/fd/9\nif flock -n dist/.publish.lock true; then exit 9; fi\n"
                        "printf x >> calls\nmkdir -p platform/android/build/outputs/apk/release\n"
                        "cp input.apk platform/android/build/outputs/apk/release/android-release.apk\n")
        fake.chmod(0o700)
        data = root/"input.apk"
        data.write_bytes(b"published bytes")
        env = {**os.environ,"GRADLE":str(fake),"VERSION_NAME":"1.2.3","VERSION_CODE":"123"}
        def build(ok):
            result = subprocess.run(["bash", str(entry)], cwd=root, env=env, capture_output=True, text=True)
            self.assertEqual(result.returncode == 0, ok, result.stderr)
        dist.mkdir()
        apk = dist/"Reduction-v1.2.3.apk"
        manifest = dist/"manifest.json"
        manifest.write_text(json.dumps({"apk":apk.name,"sha256":publisher.sha(data)}))
        with (dist/".publish.lock").open("a+b") as lock:
            fcntl.flock(lock,fcntl.LOCK_EX)
            build(False)
        owner = dist/".android-release/owner.json"
        publisher.save(owner,{"state":"another state","target":"1.2.3"})
        build(False)
        self.assertFalse((root/"calls").exists())
        env["VERSION_NAME"] = "1.2.5-preview"
        build(True)
        self.assertEqual((dist/"Reduction-v1.2.5-preview.apk").read_bytes(),data.read_bytes())
        env["VERSION_NAME"] = "1.2.3"
        owner.unlink()
        build(True)
        first = apk.stat().st_ino
        build(True)
        self.assertEqual(apk.stat().st_ino, first)
        data.write_bytes(b"new bytes")
        build(False)
        self.assertEqual(apk.read_bytes(), b"published bytes")
        apk.unlink()
        build(False)
        self.assertFalse(apk.exists())
        env["VERSION_NAME"] = "1.2.4"
        build(True)
        newer = dist/"Reduction-v1.2.4.apk"
        self.assertEqual(newer.read_bytes(), b"new bytes")
        data.write_bytes(b"another local build")
        build(False)
        self.assertEqual(newer.read_bytes(), b"new bytes")
        self.assertEqual(list(dist.glob(".build-apk-*")),[])

    def test_state_directory_can_also_be_the_artifact_directory(self):
        with patch.object(publisher, "DIST", self.state), patch.object(publisher, "publish") as publish:
            with patch.object(sys, "argv", ["publish", "resume"]):
                publisher.main()
        publish.assert_called_once_with("resume", None)

    def test_cli_serializes_shared_state_and_shared_dist(self):
        with patch.object(sys, "argv", ["publish", "resume"]):
            for shared in ("STATE", "DIST"):
                with self.subTest(shared=shared):
                    def contend(*args):
                        other = self.root.parent / "other"
                        different = {"DIST": other / "dist"} if shared == "STATE" else {"STATE": other / "state"}
                        with patch.multiple(publisher, **different), patch.object(publisher, "publish") as inner:
                            with self.assertRaisesRegex(ValueError, "已有发布正在执行"):
                                publisher.main()
                            inner.assert_not_called()

                    with patch.object(publisher, "publish", side_effect=contend) as outer:
                        publisher.main()
                    outer.assert_called_once()

