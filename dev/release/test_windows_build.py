"""Windows packager inputs are bound to the bytes recorded by the desktop JAR."""
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
import json
from unittest.mock import patch
from zipfile import ZipFile

import bundle_windows_cards as windows


def relay_payload(bundle):
    hashes = {}
    for name in windows.SHELL_OUTPUTS:
        path = bundle / "shell" / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(b"MZfixture" if name.endswith(".exe") else b"fixture")
    for name in windows.SHELL_FILES:
        if name.startswith("public-sync/"):
            path = bundle / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(name.encode())
            hashes["device/windows/" + name] = windows.digest(path.read_bytes())
    return hashes


class WindowsBuildContract(unittest.TestCase):
    def test_package_seal_requires_a_real_compiled_shell(self):
        with TemporaryDirectory() as directory:
            bundle = Path(directory)
            with self.assertRaisesRegex(ValueError, "Missing compiled shell"):
                windows.seal_bundle(bundle)
            relay_payload(bundle)
            (bundle / "shell/ReductionPet.exe").write_bytes(b"bad")
            with self.assertRaisesRegex(ValueError, "Invalid compiled Windows shell"):
                windows.seal_bundle(bundle)

    def test_relay_recovery_marker_requires_matching_deployment_files(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            bundle = root / "bundle"
            (bundle / "lib").mkdir(parents=True)
            (bundle / "release-id.txt").write_text("fixture")
            helper = "device/windows/src/main/kotlin/com/mindtravel/reduction/desktop/WindowsLibraryRecovery.kt"
            marker = root / helper
            marker.parent.mkdir(parents=True)
            marker.write_bytes(b"test source")
            manifest = {helper: windows.digest(marker.read_bytes()), **relay_payload(bundle)}
            content = "\n".join(f"{value}  {name}" for name, value in manifest.items()).encode()
            with ZipFile(bundle / "lib/desktop.jar", "w") as jar:
                jar.writestr("reduction-source-manifest.txt", content)
                jar.writestr("reduction-source-version.txt", windows.digest(content))
                jar.writestr("com/mindtravel/reduction/desktop/WindowsLibraryRecovery.class", b"fixture")
            with patch.object(windows, "REPO", root):
                windows.seal_bundle(bundle)
                self.assertEqual(json.loads((bundle / "release-manifest.json").read_text())["publicRelayRecovery"], 1)
                owner = bundle / "public-sync/owner.ps1"
                owner.unlink(missing_ok=True)
                with self.assertRaisesRegex(ValueError, "Relay payload differs"):
                    windows.seal_bundle(bundle)
                owner.write_bytes(b"public-sync/owner.ps1")
                (bundle / "public-sync/serve.py").write_bytes(b"stale adapter")
                with self.assertRaisesRegex(ValueError, "Relay payload differs"):
                    windows.seal_bundle(bundle)

    def test_seal_requires_the_fingerprinted_personal_recovery_helper(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            bundle = root/"bundle"
            (bundle/"lib").mkdir(parents=True)
            (bundle/"release-id.txt").write_text("1.2.3-" + "a"*32)
            source = "device/windows/src/main/kotlin/com/mindtravel/reduction/desktop/WindowsLibraryRecovery.kt"
            entry = "com/mindtravel/reduction/desktop/WindowsLibraryRecovery.class"
            (root/source).parent.mkdir(parents=True)
            (root/source).write_text("fixture helper")
            hashes = {source: windows.digest((root/source).read_bytes()), **relay_payload(bundle)}
            manifest = "\n".join(f"{value}  {path}" for path, value in hashes.items()).encode()
            jar_file = bundle/"lib/desktop.jar"
            with ZipFile(jar_file,"w") as jar:
                jar.writestr("reduction-source-manifest.txt",manifest)
                jar.writestr("reduction-source-version.txt",windows.digest(manifest))
            with patch.object(windows,"REPO",root):
                with self.assertRaisesRegex(ValueError,"recovery helper"):
                    windows.seal_bundle(bundle)
                with ZipFile(jar_file,"a") as jar:
                    jar.writestr(entry,b"fixture class")
                windows.seal_bundle(bundle)
                self.assertEqual(windows.json.loads((bundle/"release-manifest.json").read_bytes())["personalLibraryRecovery"],1)
                (root/source).write_text("other generation")
                with self.assertRaisesRegex(ValueError,"recovery helper"):
                    windows.seal_bundle(bundle)

    def test_versions_cannot_mix_at_the_packaging_boundary(self):
        with TemporaryDirectory() as directory:
            temp = Path(directory)
            checkout = temp / "checkout"
            bundle = temp / "package/bundle"
            renderer = temp / "sealed"
            paths = (
                windows.EXPORT_ROUTES,
                *(f"device/windows/{name}" for name in windows.SHELL_FILES),
                *(f"device/windows/{name}" for name in windows.NATIVE_INPUTS),
                "device/windows/install-package.ps1",
                *(f"device/windows/card/{name}" for name in windows.CARD_FILES),
                *(f"device/windows/card/render/{name}" for name in windows.RENDER_INPUTS),
                *windows.PACKAGING_INPUTS,
            )
            for path in paths:
                file = checkout / path
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_bytes(path.encode())
            config_path = "dev/release/config/settings.json"
            config_data = b"payload configuration belonging to this build"
            manifest = "\n".join(f"{windows.digest((checkout / path).read_bytes())}  {path}" for path in paths)
            manifest = f"{manifest}\n{windows.digest(config_data)}  {config_path}".encode()
            jar_file = temp / "desktop.jar"

            def write_jar(config):
                with ZipFile(jar_file, "w") as jar:
                    jar.writestr("reduction-source-manifest.txt", manifest)
                    jar.writestr("reduction-source-version.txt", windows.digest(manifest))
                library = bundle / "lib"
                library.mkdir(parents=True, exist_ok=True)
                with ZipFile(library / "application.jar", "w") as jar:
                    jar.writestr("release/" + config_path.removeprefix("dev/release/config/"), config)

            write_jar(config_data)
            with patch.object(windows, "REPO", checkout), ZipFile(jar_file) as jar:
                windows.stage_build_inputs(bundle, jar, renderer)
                self.assertEqual((bundle / "card-runtime" / windows.EXPORT_ROUTES).read_bytes(), windows.EXPORT_ROUTES.encode())
                worker = "device/windows/card/files.py"
                (checkout / worker).write_bytes(b"new version of worker")
                self.assertEqual((bundle / "card-runtime/desktop/card/files.py").read_bytes(), worker.encode())
                with self.assertRaisesRegex(ValueError, "package input disagree: device/windows/card/files.py"):
                    windows.stage_build_inputs(bundle, jar, renderer)
            write_jar(b"configuration from a different version")
            with ZipFile(jar_file) as jar:
                with self.assertRaisesRegex(ValueError, "configuration from another build"):
                    windows.verified_build(jar, bundle / "lib")
            write_jar(config_data)
            with ZipFile(bundle / "lib/other.jar", "w") as duplicate:
                duplicate.writestr("release/settings.json", config_data)
            with ZipFile(jar_file) as jar:
                with self.assertRaisesRegex(ValueError, "expects a single provider in application.jar"):
                    windows.verified_build(jar, bundle / "lib")


if __name__ == "__main__":
    unittest.main()
