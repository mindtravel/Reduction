import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

from android_transport import sha
from verify_windows_receipts import LEGACY_WINDOWS_CHECKS, REQUIRED, verify, verify_windows_seal


class WindowsReceiptTest(unittest.TestCase):
    def receipts(self):
        return [dict(schema=1, suite=suite, checks=sorted(checks), packageSha256="a"*64,
                     manifestSha256="b"*64, sourceVersion="c"*64, releaseId="1.0.0-"+"d"*32)
                for suite, checks in REQUIRED.items()]

    def test_every_suite_must_cover_the_same_package(self):
        receipts = self.receipts()
        self.assertEqual(verify(receipts)["packageSha256"], "a"*64)
        for field in ("packageSha256", "manifestSha256", "sourceVersion", "releaseId"):
            with self.subTest(field=field):
                changed = self.receipts()
                changed[1][field] = "another candidate"
                with self.assertRaisesRegex(ValueError, "candidates differ"):
                    verify(changed)

    def test_missing_or_skipped_suites_cannot_pass(self):
        receipts = self.receipts()
        with self.assertRaisesRegex(ValueError, "Every Windows"):
            verify(receipts[:1])
        receipts[1]["checks"] = []
        with self.assertRaisesRegex(ValueError, "Incomplete"):
            verify(receipts)

    def test_required_package_contracts_cannot_be_skipped(self):
        for check in ("CAPTURE01", "CARD01"):
            with self.subTest(check=check):
                receipts = self.receipts()
                package = next(receipt for receipt in receipts if receipt["suite"] == "Package")
                package["checks"].remove(check)
                with self.assertRaisesRegex(ValueError, "Incomplete"):
                    verify(receipts)

    def test_relay_owner_contract_cannot_be_skipped(self):
        receipts = self.receipts()
        interactive = next(receipt for receipt in receipts if receipt["suite"] == "Interactive")
        interactive["checks"] = [check for check in interactive["checks"] if check != "RELAY01"]
        with self.assertRaisesRegex(ValueError, "Incomplete"):
            verify(receipts)


class LegacyWindowsSealTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.apk = Path(directory.name) / "signed.apk"
        self.receipt = Path(directory.name) / "verification.json"
        with ZipFile(self.apk, "w") as archive:
            archive.writestr("reduction-source-version.txt", "a" * 64)
            archive.writestr("classes.dex", b"signed candidate fixture")
        self.record = {
            "schema": 1, "mode": "local-windows-contracts", "apkSha256": sha(self.apk),
            "sourceVersion": "a" * 64, "checks": sorted(LEGACY_WINDOWS_CHECKS),
        }

    def seal(self, **changes):
        self.receipt.write_text(json.dumps({**self.record, **changes}), encoding="utf-8")
        return sha(self.receipt)

    def test_accepts_original_receipt_and_rejects_changed_apk(self):
        expected = self.seal()
        verify_windows_seal(self.apk, self.receipt, expected)
        with ZipFile(self.apk, "a") as archive:
            archive.writestr("changed", b"another generation")
        with self.assertRaisesRegex(ValueError, "APK differs"):
            verify_windows_seal(self.apk, self.receipt, expected)

    def test_rejects_changed_receipt_even_when_its_fields_match(self):
        expected = self.seal()
        with self.receipt.open("a", encoding="utf-8") as stream:
            stream.write("\n")
        with self.assertRaisesRegex(ValueError, "receipt changed"):
            verify_windows_seal(self.apk, self.receipt, expected)

    def test_rejects_wrong_source_or_incomplete_checks(self):
        for change in ({"sourceVersion": "b" * 64}, {"checks": self.record["checks"][1:]}):
            with self.subTest(change=change):
                with self.assertRaisesRegex(ValueError, "incomplete Windows verification"):
                    verify_windows_seal(self.apk, self.receipt, self.seal(**change))


if __name__ == "__main__":
    unittest.main()
