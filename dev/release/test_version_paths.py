"""Version defaults and sealed fingerprints follow their actual source owner."""
import hashlib
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import android_publish as publisher
import internal_build as builder
from source_layout import VERSION_FILE, version_file


class VersionPathsTest(unittest.TestCase):
    initial = b"# Historical release 1.0.0 stays unchanged\r\nversionName=1.2.3\r\nversionCode=73\r\n"

    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)

    def write(self, name, data):
        target = self.root / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        return target

    def test_reads_and_updates_new_and_historical_version_files_without_rewriting_history(self):
        for relative in ("version.properties", VERSION_FILE):
            with self.subTest(relative=relative):
                target = self.write(relative, self.initial)
                legacy = self.root / "version.properties"
                legacy_bytes = None
                if relative == VERSION_FILE:
                    legacy_bytes = legacy.read_bytes()
                with patch.object(publisher, "ROOT", self.root):
                    self.assertEqual(version_file(self.root), target)
                    self.assertEqual(publisher.product_defaults(), {"versionName": "1.2.3", "versionCode": 73})
                    self.assertEqual(builder.version_properties(self.root), ("1.2.3", 73))
                    publisher.set_defaults({"versionName": "1.2.4", "versionCode": 74})
                    expected = self.initial.replace(b"versionName=1.2.3", b"versionName=1.2.4").replace(b"versionCode=73", b"versionCode=74")
                    self.assertEqual(target.read_bytes(), expected)
                    self.assertEqual(builder.version_properties(self.root), ("1.2.4", 74))
                    publisher.set_defaults({"versionName": "1.2.4", "versionCode": 74})
                    self.assertEqual(target.read_bytes(), expected)
                    with self.assertRaisesRegex(ValueError, "lower local product version"):
                        publisher.set_defaults({"versionName": "1.2.2", "versionCode": 72})
                    self.assertEqual(target.read_bytes(), expected)
                if legacy_bytes is not None:
                    self.assertEqual(legacy.read_bytes(), legacy_bytes)

    def test_current_path_never_falls_back_to_a_stale_root_copy_when_present_but_invalid(self):
        self.write("version.properties", self.initial)
        current = self.root / VERSION_FILE
        current.mkdir(parents=True)
        self.assertEqual(version_file(self.root), current)
        with patch.object(publisher, "ROOT", self.root), self.assertRaises(IsADirectoryError):
            publisher.product_defaults()

    def test_version_move_during_default_update_is_a_concurrent_edit(self):
        legacy = self.write("version.properties", self.initial)
        original = publisher.product_defaults

        def moved():
            value = original()
            self.write(VERSION_FILE, self.initial)
            return value

        with patch.object(publisher, "ROOT", self.root), patch.object(publisher, "product_defaults", side_effect=moved):
            with self.assertRaisesRegex(ValueError, "Concurrent edit"):
                publisher.set_defaults({"versionName": "1.2.4", "versionCode": 74})
        self.assertEqual(legacy.read_bytes(), self.initial)
        self.assertEqual((self.root / VERSION_FILE).read_bytes(), self.initial)

    def sealed_pair(self, names):
        hashes = {name: builder.sha(self.root / name) for name in names}
        manifest = "\n".join(digest + "  " + name for name, digest in hashes.items()).encode()
        source = hashlib.sha256(manifest).hexdigest()
        outputs = [self.root / "fixture.apk", self.root / "fixture.jar"]
        for target in outputs:
            with ZipFile(target, "w") as archive:
                archive.writestr("reduction-source-manifest.txt", manifest)
                archive.writestr("reduction-source-version.txt", source)
        return *outputs, hashes, source

    def test_compiled_version_fingerprint_uses_new_and_historical_sealed_paths(self):
        for android, relative in (("device/android", "version.properties"), ("platform/android", VERSION_FILE)):
            with self.subTest(relative=relative):
                self.write(relative, self.initial)
                build_file = android + "/build.gradle.kts"
                self.write(build_file, b"synthetic Android build")
                apk, jar, hashes, source = self.sealed_pair((build_file, relative))
                sdk = self.root / "sdk"
                for name in ("aapt", "apksigner"):
                    self.write("sdk/build-tools/35.0.0/" + name, b"synthetic tool")
                with patch.object(builder.subprocess, "check_output", return_value=
                                  "package: name='com.mindtravel.deepseekassistant.internal' versionCode='73' versionName='1.2.3'\n"), \
                     patch.object(builder.subprocess, "run") as signer:
                    self.assertEqual(builder.verify_android_desktop(self.root, apk, jar, "1.2.3", 73,
                                     {"ANDROID_HOME": str(sdk)}, hashes), source)
                    signer.assert_called_once()

    def test_old_manifest_cannot_substitute_a_stale_version_for_current_build_defaults(self):
        self.write("version.properties", self.initial)
        self.write(VERSION_FILE, self.initial.replace(b"1.2.3", b"1.2.4"))
        build_file = "platform/android/build.gradle.kts"
        self.write(build_file, b"synthetic Android build")
        apk, jar, hashes, _ = self.sealed_pair((build_file, "version.properties"))
        with self.assertRaisesRegex(ValueError, "Incomplete compiled source manifest"):
            builder.verify_android_desktop(self.root, apk, jar, "1.2.3", 73, {}, hashes)


if __name__ == "__main__":
    unittest.main()
