"""Regression tests for the public artifact read-back; no signing keys or network needed."""
import hashlib
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from android_transport import Transport


class PublicAssetTest(unittest.TestCase):
    def test_resume_reuses_finished_public_ranges_and_verifies_the_joined_bytes(self):
        chunk = 512 * 1024
        data = b"".join(bytes([i]) * chunk for i in range(17))
        expected = hashlib.sha256(data).hexdigest()
        transport = Transport.__new__(Transport)
        transport.windows = False
        transport.curl = ["fixture-curl"]
        transport.manifest_url = "https://fixture.example/releases/manifest.json"
        transport.length = lambda name: len(data)
        failing = True
        requests = []

        def curl(arguments):
            start, end = map(int, arguments[arguments.index("--range") + 1].split("-"))
            requests.append(start)
            if start == chunk and failing:
                raise subprocess.CalledProcessError(56, "fixture-curl")
            target = Path(arguments[arguments.index("--output") + 1])
            target.write_bytes(data[start:end + 1])
            return b"206"

        with TemporaryDirectory() as folder, patch("android_transport.subprocess.check_output", side_effect=curl):
            dest = Path(folder) / "fixture.apk"
            with self.assertRaises(subprocess.CalledProcessError):
                transport.download(dest.name, expected, dest)
            self.assertFalse(dest.exists())
            cache, = Path(folder).glob(".ranges-*")
            complete = {int(part.name) for part in cache.iterdir()}
            self.assertTrue(complete)
            requests.clear()
            failing = False
            transport.download(dest.name, expected, dest)
            self.assertTrue(complete.isdisjoint(requests))
            self.assertEqual(dest.read_bytes(), data)
            self.assertFalse(cache.exists())

    def test_short_patch_accepts_a_normal_full_response(self):
        data = b"published patch"
        transport = Transport.__new__(Transport)
        transport.windows = False
        transport.curl = ["fixture-curl"]
        transport.manifest_url = "https://fixture.example/releases/manifest.json"
        transport.length = lambda name: len(data)

        def curl(arguments, check):
            self.assertTrue(check)
            self.assertNotIn("--range", arguments)
            Path(arguments[arguments.index("--output") + 1]).write_bytes(data)

        with TemporaryDirectory() as folder, patch("android_transport.subprocess.run", side_effect=curl):
            dest = Path(folder) / "fixture.bin"
            transport.download(dest.name, hashlib.sha256(data).hexdigest(), dest)
            self.assertEqual(dest.read_bytes(), data)

    def test_completed_copy_cannot_hide_a_changed_public_download(self):
        good, changed = b"correct", b"changed"
        digest = hashlib.sha256(good).hexdigest()
        t = Transport.__new__(Transport)
        t.windows, t.curl = False, ["fixture-curl"]
        t.manifest_url = "https://fixture.example/manifest.json"
        t.length = lambda name: len(changed)
        def public_get(args, check):
            Path(args[args.index("--output") + 1]).write_bytes(changed)
        with TemporaryDirectory() as folder, patch("android_transport.subprocess.run", side_effect=public_get) as get:
            dest = Path(folder) / "release-1.2.3.json"
            dest.write_bytes(good)
            with self.assertRaisesRegex(ValueError, "Public SHA-256 mismatch"):
                t.download(dest.name, digest, dest)
            get.assert_called_once()
            self.assertEqual(dest.read_bytes(), good)


if __name__ == "__main__":
    unittest.main()
