"""Regression tests for the public artifact read-back; no signing keys or network needed."""
import hashlib
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from android_transport import PublicReadbackContext, Transport, public_range_cache_directory


CHUNK = 512 * 1024
MISSING = object()


def payload(parts=17):
    return b"".join(bytes([index]) * CHUNK for index in range(parts))


class PublicAssetTest(unittest.TestCase):
    def transport(self, data):
        transport = Transport.__new__(Transport)
        transport.windows = False
        transport.curl = ["fixture-curl"]
        transport.manifest_url = "https://fixture.example/releases/manifest.json"
        transport.length = lambda name: len(data)
        return transport

    @staticmethod
    def answer(data, header=None, status=b"206", encoding=None):
        def curl(arguments):
            start, end = map(int, arguments[arguments.index("--range") + 1].split("-")) \
                if "--range" in arguments else (0, len(data) - 1)
            if "--dump-header" in arguments:
                header_path = Path(arguments[arguments.index("--dump-header") + 1])
                if header is MISSING:
                    header_path.write_text(f"HTTP/1.1 {status.decode()} Test\r\n\r\n")
                else:
                    value = header if header is not None else f"bytes {start}-{end}/{len(data)}"
                    header_path.write_text(
                        f"HTTP/1.1 {status.decode()} Test\r\nContent-Range: {value}\r\n"
                        + (f"Content-Encoding: {encoding}\r\n" if encoding else "") + "\r\n")
            Path(arguments[arguments.index("--output") + 1]).write_bytes(
                data[start:end + 1] if "--range" in arguments else data)
            return status
        return curl

    def test_resume_reuses_finished_public_ranges_and_verifies_the_joined_bytes(self):
        data = payload()
        expected = hashlib.sha256(data).hexdigest()
        transport = self.transport(data)
        failing = True
        requests = []

        def curl(arguments):
            start, end = map(int, arguments[arguments.index("--range") + 1].split("-"))
            requests.append(start)
            if start == CHUNK and failing:
                raise subprocess.CalledProcessError(56, "fixture-curl")
            Path(arguments[arguments.index("--dump-header") + 1]).write_text(
                f"HTTP/1.1 206 Test\r\nContent-Range: bytes {start}-{end}/{len(data)}\r\n\r\n")
            Path(arguments[arguments.index("--output") + 1]).write_bytes(data[start:end + 1])
            return b"206"

        with TemporaryDirectory() as folder, \
                patch("android_transport.tempfile.gettempdir", return_value=folder), \
                patch("android_transport.subprocess.check_output", side_effect=curl):
            dest = Path(folder) / "fixture.apk"
            cache = Path(folder) / "reduction-public-ranges" / f"{expected}-{CHUNK}"
            with self.assertRaises(subprocess.CalledProcessError):
                transport.download(dest.name, expected, dest)
            self.assertFalse(dest.exists())
            complete = {int(part.name) for part in cache.iterdir() if part.name.isdigit()}
            self.assertTrue(complete)
            requests.clear()
            failing = False
            transport.download(dest.name, expected, dest)
            self.assertTrue(complete.isdisjoint(requests))
            self.assertEqual(dest.read_bytes(), data)
            self.assertFalse(cache.exists())

    def test_partial_response_requires_exact_content_range(self):
        data = payload()
        expected = hashlib.sha256(data).hexdigest()
        for header in (f"bytes 0-{CHUNK - 1}/{len(data)}", f"bytes 0-{CHUNK - 1}/{len(data) + 1}", MISSING):
            with self.subTest(header=header), TemporaryDirectory() as folder, \
                    patch("android_transport.tempfile.gettempdir", return_value=folder), \
                    patch("android_transport.subprocess.check_output",
                          side_effect=self.answer(data, header=header)):
                transport = self.transport(data)
                dest = Path(folder) / "fixture.apk"
                with self.assertRaisesRegex(ValueError, "Content-Range"):
                    transport.download(dest.name, expected, dest)
                self.assertFalse(dest.exists())
                cache = public_range_cache_directory(None, transport.manifest_url, dest.name,
                                                     expected, len(data), CHUNK)
                self.assertFalse(cache.exists(), "Protocol failure kept untrusted ranges")

    def test_nonidentity_content_encoding_is_rejected(self):
        data = payload()
        expected = hashlib.sha256(data).hexdigest()
        for encoding in ("gzip", "br", "deflate"):
            with self.subTest(encoding=encoding), TemporaryDirectory() as folder, \
                    patch("android_transport.tempfile.gettempdir", return_value=folder), \
                    patch("android_transport.subprocess.check_output",
                          side_effect=self.answer(data, encoding=encoding)):
                transport = self.transport(data)
                dest = Path(folder) / "fixture.apk"
                with self.assertRaisesRegex(ValueError, "Content-Encoding"):
                    transport.download(dest.name, expected, dest)
                self.assertFalse(dest.exists())

    def test_unproven_preexisting_parts_are_not_accepted(self):
        data = payload()
        expected = hashlib.sha256(data).hexdigest()
        transport = self.transport(data)
        requests = []
        context = PublicReadbackContext("fresh-transaction", "fresh-epoch", "reverification")

        def curl(arguments):
            start, end = map(int, arguments[arguments.index("--range") + 1].split("-"))
            requests.append(start)
            Path(arguments[arguments.index("--dump-header") + 1]).write_text(
                f"HTTP/1.1 206 Test\r\nContent-Range: bytes {start}-{end}/{len(data)}\r\n\r\n")
            Path(arguments[arguments.index("--output") + 1]).write_bytes(data[start:end + 1])
            return b"206"

        with TemporaryDirectory() as folder, \
                patch("android_transport.tempfile.gettempdir", return_value=folder), \
                patch("android_transport.subprocess.check_output", side_effect=curl):
            dest = Path(folder) / "fixture.apk"
            cache = public_range_cache_directory(context, transport.manifest_url, dest.name,
                                                 expected, len(data), CHUNK)
            cache.mkdir(parents=True)
            for start in range(0, len(data), CHUNK):
                (cache / str(start)).write_bytes(data[start:start + CHUNK])
            transport.download(dest.name, expected, dest, context=context)
            self.assertEqual(sorted(requests), list(range(0, len(data), CHUNK)))
            self.assertEqual(dest.read_bytes(), data)

    def test_range_200_full_get_rejects_nonidentity_encoding(self):
        data = payload()
        expected = hashlib.sha256(data).hexdigest()
        transport = self.transport(data)

        def curl(arguments):
            target = Path(arguments[arguments.index("--output") + 1])
            if "--range" in arguments:
                target.write_bytes(data)
                return b"200"
            Path(arguments[arguments.index("--dump-header") + 1]).write_text(
                "HTTP/1.1 200 Test\r\nContent-Encoding: gzip\r\n\r\n")
            target.write_bytes(data)
            return b"200"

        with TemporaryDirectory() as folder, \
                patch("android_transport.tempfile.gettempdir", return_value=folder), \
                patch("android_transport.subprocess.check_output", side_effect=curl):
            dest = Path(folder) / "fixture.apk"
            with self.assertRaisesRegex(ValueError, "Content-Encoding"):
                transport.download(dest.name, expected, dest)
            self.assertFalse(dest.exists())

    def test_range_ignoring_server_falls_back_to_one_full_get(self):
        data = payload()
        expected = hashlib.sha256(data).hexdigest()
        transport = self.transport(data)
        full_gets = []

        def curl(arguments):
            target = Path(arguments[arguments.index("--output") + 1])
            if "--range" in arguments:
                target.write_bytes(data)
                return b"200"
            full_gets.append(True)
            target.write_bytes(data)
            return b"200"

        with TemporaryDirectory() as folder, \
                patch("android_transport.tempfile.gettempdir", return_value=folder), \
                patch("android_transport.subprocess.check_output", side_effect=curl):
            dest = Path(folder) / "fixture.apk"
            transport.download(dest.name, expected, dest)
            self.assertEqual(dest.read_bytes(), data)
            self.assertEqual(full_gets, [True])

    def test_range_200_without_a_successful_full_get_blocks_destination(self):
        data = payload()
        expected = hashlib.sha256(data).hexdigest()
        transport = self.transport(data)

        def curl(arguments):
            target = Path(arguments[arguments.index("--output") + 1])
            if "--range" in arguments:
                target.write_bytes(data)
                return b"200"
            target.write_bytes(b"X" * len(data))
            return b"200"

        with TemporaryDirectory() as folder, \
                patch("android_transport.tempfile.gettempdir", return_value=folder), \
                patch("android_transport.subprocess.check_output", side_effect=curl):
            dest = Path(folder) / "fixture.apk"
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                transport.download(dest.name, expected, dest)
            self.assertFalse(dest.exists())

    def test_fresh_epoch_does_not_reuse_completed_ranges_from_another_context(self):
        data = payload()
        expected = hashlib.sha256(data).hexdigest()
        transport = self.transport(data)
        requests = []

        def curl(arguments):
            start, end = map(int, arguments[arguments.index("--range") + 1].split("-"))
            requests.append(start)
            Path(arguments[arguments.index("--dump-header") + 1]).write_text(
                f"HTTP/1.1 206 Test\r\nContent-Range: bytes {start}-{end}/{len(data)}\r\n\r\n")
            Path(arguments[arguments.index("--output") + 1]).write_bytes(data[start:end + 1])
            return b"206"

        with TemporaryDirectory() as folder, \
                patch("android_transport.tempfile.gettempdir", return_value=folder), \
                patch("android_transport.subprocess.check_output", side_effect=curl):
            dest = Path(folder) / "fixture.apk"
            legacy = public_range_cache_directory(None, transport.manifest_url, dest.name,
                                                  expected, len(data), CHUNK)
            old = public_range_cache_directory(
                PublicReadbackContext("old-transaction", "old-epoch", "publication"),
                transport.manifest_url, dest.name, expected, len(data), CHUNK)
            for cache in (legacy, old):
                cache.mkdir(parents=True)
                for start in range(0, len(data), CHUNK):
                    (cache / str(start)).write_bytes(data[start:start + CHUNK])
            transport.download(
                dest.name, expected, dest,
                context=PublicReadbackContext("new-transaction", "new-epoch", "reverification"))
            self.assertEqual(sorted(requests), list(range(0, len(data), CHUNK)))
            self.assertEqual(dest.read_bytes(), data)

    def test_short_patch_accepts_a_normal_full_response(self):
        data = b"published patch"
        transport = self.transport(data)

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
        t = self.transport(changed)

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
