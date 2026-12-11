"""UT01: the install stage places files first and switches the manifest last."""
import hashlib
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import update_placement


def digest(data):
    return hashlib.sha256(data).hexdigest()


def write_release(folder, version, code, apk, patch=None):
    folder.mkdir(parents=True, exist_ok=True)
    manifest = {"versionName": version, "versionCode": code, "apk": f"Reduction-v{version}.apk",
                "sha256": digest(apk)}
    (folder / manifest["apk"]).write_bytes(apk)
    if patch is not None:
        name = f"patch-{code - 1}-{code}.bin"
        (folder / name).write_bytes(patch)
        manifest["patch"] = {"fromVersionCode": code - 1, "apk": name, "sha256": digest(patch)}
    raw = (json.dumps(manifest) + "\n").encode()
    (folder / "manifest.json").write_bytes(raw)
    seal = {"channel": "beta", "version": version, "code": code, "manifest": digest(raw)}
    (folder / "seal.json").write_text(json.dumps(seal))
    return seal, manifest, raw


class UpdatePlacementTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.source = self.root / "sealed"
        self.destination = self.root / "data/updates/beta"
        self.evidence = Path(os.environ.get("REDUCTION_UPDATE_EVIDENCE_DIR") or
                             Path(__file__).resolve().parents[2] / "app/desktop-host/build/reports/update-routes")

    def test_ut01_files_arrive_before_the_manifest_switch(self):
        apk, patch_bytes = b"apk one", b"patch one"
        seal, manifest, raw = write_release(self.source, "1.2.3", 123, apk, patch_bytes)

        result = update_placement.place(self.source / "seal.json", self.source, self.destination)

        placed = json.loads((self.destination / "manifest.json").read_bytes())
        self.assertEqual(placed["versionName"], "1.2.3")
        self.assertEqual({row["name"]: row["size"] for row in placed["files"]},
                         {"Reduction-v1.2.3.apk": len(apk), manifest["patch"]["apk"]: len(patch_bytes)})
        self.assertTrue(all(len(row["sha256"]) == 64 for row in placed["files"]))
        first_placed = (self.destination / "manifest.json").read_bytes()
        self.assertEqual((self.destination / "Reduction-v1.2.3.apk").read_bytes(), apk)
        self.assertEqual((self.destination / manifest["patch"]["apk"]).read_bytes(), patch_bytes)
        self.assertEqual(result["version"], "1.2.3")
        self.assertEqual(sorted(result["files"]), sorted(["Reduction-v1.2.3.apk", manifest["patch"]["apk"]]))
        self.assertEqual(self.destination.stat().st_mode & 0o777, 0o700)

        # The old manifest is the last switch: a failure there leaves every new file on disk
        # but keeps the previously selected version in manifest.json.
        next_apk = b"apk two"
        next_seal, _, next_raw = write_release(self.source, "1.3.0", 124, next_apk)
        with patch.object(update_placement, "_replace_manifest", side_effect=OSError("disk full")):
            with self.assertRaises(OSError):
                update_placement.place(self.source / "seal.json", self.source, self.destination)
        self.assertEqual((self.destination / "manifest.json").read_bytes(), first_placed)
        self.assertEqual((self.destination / "Reduction-v1.3.0.apk").read_bytes(), next_apk)

        # Retrying the same sealed release switches the manifest and keeps both versions.
        update_placement.place(self.source / "seal.json", self.source, self.destination)
        latest = json.loads((self.destination / "manifest.json").read_bytes())
        self.assertEqual(latest["versionName"], "1.3.0")
        self.assertEqual(latest["files"], [{"name": "Reduction-v1.3.0.apk", "size": len(next_apk),
                                            "sha256": digest(next_apk)}])
        self.assertTrue((self.destination / "Reduction-v1.2.3.apk").is_file())
        evidence = {
            "schema": 1, "producer": "test_update_placement",
            "cases": [{"id": "UT01", "trace": [{"event": "UT01", "state": "Offered"}],
                       "filesPlacedBeforeManifest": True, "oldManifestOnFailure": True,
                       "versionsRetained": 2}],
        }
        self.evidence.mkdir(parents=True, exist_ok=True)
        (self.evidence / "install.json").write_text(json.dumps(evidence))

    def test_bad_digest_keeps_the_old_manifest(self):
        old_seal, _, old_raw = write_release(self.source, "1.2.3", 123, b"old apk")
        update_placement.place(self.source / "seal.json", self.source, self.destination)
        old_placed = (self.destination / "manifest.json").read_bytes()
        seal, manifest, _ = write_release(self.source, "1.3.0", 124, b"new apk")
        (self.source / manifest["apk"]).write_bytes(b"tampered")
        with self.assertRaisesRegex(ValueError, "digest differs"):
            update_placement.place(self.source / "seal.json", self.source, self.destination)
        self.assertEqual((self.destination / "manifest.json").read_bytes(), old_placed)
        self.assertFalse((self.destination / "Reduction-v1.3.0.apk").exists())

    def test_older_versions_are_removed_but_manifest_files_stay(self):
        old = write_release(self.source, "1.2.3", 123, b"apk 123", b"patch 123")
        update_placement.place(self.source / "seal.json", self.source, self.destination)
        second = write_release(self.source, "1.3.0", 124, b"apk 130", b"patch 130")
        update_placement.place(self.source / "seal.json", self.source, self.destination)
        third = write_release(self.source, "1.4.0", 125, b"apk 140", b"patch 140")
        result = update_placement.place(self.source / "seal.json", self.source, self.destination)

        self.assertIn(old[1]["apk"], result["removed"])
        self.assertFalse((self.destination / old[1]["apk"]).exists())
        for kept in (second[1]["apk"], second[1]["patch"]["apk"],
                     third[1]["apk"], third[1]["patch"]["apk"]):
            self.assertTrue((self.destination / kept).is_file(), kept)
        self.assertEqual(json.loads((self.destination / "manifest.json").read_bytes())["versionName"], "1.4.0")


if __name__ == "__main__":
    unittest.main()
