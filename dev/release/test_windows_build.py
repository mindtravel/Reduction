"""Windows packager inputs are bound to the bytes recorded by the desktop JAR."""
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
import json
from unittest.mock import patch
from zipfile import ZipFile

import bundle_windows_cards as windows


def relay_payload(bundle, source_prefix="device/windows"):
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
            hashes[source_prefix + "/" + name] = windows.digest(path.read_bytes())
    return hashes


class WindowsRuntimeContract(unittest.TestCase):
    def test_windows_runtime_is_trimmed_and_validated(self):
        with TemporaryDirectory() as directory:
            bundle = Path(directory)
            library = bundle / "lib"
            library.mkdir(parents=True)
            jar = library / "sqlite-jdbc-9.jar"
            with ZipFile(jar, "w") as archive:
                archive.writestr("org/sqlite/SQLiteConnection.class", b"class")
                archive.writestr("org/sqlite/native/Windows/x86_64/sqlitejdbc.dll", b"win")
                archive.writestr("org/sqlite/native/Windows/aarch64/sqlitejdbc.dll", b"arm")
                archive.writestr("org/sqlite/native/Linux/x86_64/libsqlitejdbc.so", b"linux")
            development = bundle / "card-runtime/python/Lib/site-packages/pymupdf/mupdf-devel/include/mupdf.h"
            development.parent.mkdir(parents=True)
            development.write_bytes(b"header")
            result = windows.normalize_windows_runtime(bundle)
            self.assertEqual(result["sqliteNativeEntriesRemoved"], 2)
            self.assertTrue(result["pymupdfDevelopmentRemoved"])
            self.assertFalse(development.exists())
            with ZipFile(jar) as archive:
                names = set(archive.namelist())
            self.assertIn("org/sqlite/native/Windows/x86_64/sqlitejdbc.dll", names)
            self.assertNotIn("org/sqlite/native/Windows/aarch64/sqlitejdbc.dll", names)
            self.assertNotIn("org/sqlite/native/Linux/x86_64/libsqlitejdbc.so", names)
            windows.validate_windows_runtime(bundle)
            windows.normalize_windows_runtime(bundle)
            bad = library / "sqlite-jdbc-bad.jar"
            with ZipFile(bad, "w") as archive:
                archive.writestr("org/sqlite/native/Linux/x86_64/libsqlitejdbc.so", b"linux")
            with self.assertRaisesRegex(ValueError, "foreign SQLite natives"):
                windows.validate_windows_runtime(bundle)


class WindowsBuildContract(unittest.TestCase):
    def test_pinned_git_archive_is_official_and_checksummed(self):
        pin = windows.git_pin()
        self.assertEqual(pin["file"], pin["name"])
        self.assertRegex(pin["url"],
                         r"^https://github\.com/git-for-windows/git/releases/download/v[0-9.]+\.windows\.[0-9]+/"
                         r"MinGit-[0-9.]+-64-bit\.zip$")
        self.assertRegex(pin["sha256"], r"^[0-9a-f]{64}$")
        self.assertEqual(pin["entry"], "cmd/git.exe")
        self.assertEqual(pin["license"], "GPL-2.0-only")
        self.assertIn(f"{windows.GIT_BUNDLE}/{pin['longestPath']}", windows.bundle_paths())
        self.assertIn(f"{windows.GIT_BUNDLE}/{pin['entry']}", windows.bundle_paths())
        self.assertIn(f"{windows.GIT_BUNDLE}/manifest.json", windows.bundle_paths())

    def test_shell_builder_fetches_and_verifies_the_pinned_git(self):
        builder = (Path(__file__).resolve().parents[0] / "build-windows-shell.ps1").read_text(encoding="utf-8")
        self.assertIn("git-shell.lock", builder)
        self.assertIn("$git.url", builder)
        self.assertIn("$git.sha256", builder)
        self.assertIn("ExtractToDirectory", builder)
        self.assertIn("$gitManifestPath", builder)
        self.assertIn("$gitEntryHash", builder)

    def test_generated_programs_are_staged_from_the_distribution(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            distribution = root / "distribution"
            (distribution / "relay/lib").mkdir(parents=True)
            entry = {"schema": 1,
                     "desktop": {"mainClass": "fixture.DesktopKt", "jar": "desktop-host.jar", "lib": "lib"},
                     "relaySupervisor": {"mainClass": "fixture.RelayKt", "jar": "relay-supervisor.jar",
                                         "lib": "relay/lib"}}
            entry_file = distribution / "entry-points.json"
            entry_file.write_text(json.dumps(entry), encoding="utf-8")
            (distribution / "relay/lib/relay-supervisor.jar").write_bytes(b"relay program")
            bundle = root / "bundle"
            bundle.mkdir()
            windows.stage_program_files(bundle, distribution)
            self.assertEqual(json.loads((bundle / "entry-points.json").read_text()), entry)
            self.assertEqual((bundle / "relay/lib/relay-supervisor.jar").read_bytes(), b"relay program")
            entry_file.write_text('{"schema": 2}', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "Unsupported entry points"):
                windows.stage_program_files(bundle, distribution)

    def test_package_seal_requires_a_real_compiled_shell(self):
        with TemporaryDirectory() as directory:
            bundle = Path(directory)
            with self.assertRaisesRegex(ValueError, "Missing compiled shell"):
                windows.seal_bundle(bundle)
            relay_payload(bundle)
            (bundle / "shell/ReductionPet.exe").write_bytes(b"bad")
            with self.assertRaisesRegex(ValueError, "Invalid compiled Windows shell"):
                windows.seal_bundle(bundle)

    def test_native_workspace_seal_requires_compiled_helper_and_pinned_dependencies(self):
        with TemporaryDirectory() as directory:
            bundle = Path(directory)
            relay_payload(bundle)
            (bundle / "lib").mkdir()
            with ZipFile(bundle / "lib/desktop.jar", "w"):
                pass
            files = {"platform/windows/native/workspace-command.cs": "recorded"}
            for name in windows.WORKSPACE_HELPERS:
                payload = name.encode()
                files["platform/windows/native/" + name] = windows.digest(payload)
                (bundle / "shell" / name).write_bytes(payload)
            lock = [{"name": name, "sha256": windows.digest(name.encode())}
                    for name in ("busybox.exe", "busybox-source.tgz")]
            entry = "cmd/git.exe"
            git_files = (entry, "ucrt64/bin/git.exe", "LICENSE.txt")
            for name in git_files:
                path = bundle / "shell/git" / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"MZfixture")
            git_manifest = {"schema": 1, "version": "2.56.1.2", "release": "v2.56.1.windows.2",
                            "entry": entry, "sha256": windows.digest(b"MZfixture"),
                            "archiveSha256": "0" * 64}
            manifest_path = bundle / "shell/git/manifest.json"
            manifest_path.write_text(json.dumps(git_manifest), encoding="utf-8")
            git_lock = [{"entry": entry, "version": "2.56.1.2", "release": "v2.56.1.windows.2",
                         "longestPath": "ucrt64/bin/git.exe",
                         "fileCount": len(git_files), "sha256": "0" * 64}]

            def source(hashes, name):
                return json.dumps(git_lock if name.endswith("git-shell.lock") else lock).encode()

            with patch.object(windows, "verified_build", return_value=("version", files)), \
                    patch.object(windows, "source_bytes", side_effect=source):
                with self.assertRaisesRegex(ValueError, "compiled Windows workspace supervisor"):
                    windows.seal_bundle(bundle)
                (bundle / "shell/ReductionWorkspace.exe").write_bytes(b"MZfixture")
                (bundle / "shell/busybox.exe").write_bytes(b"busybox.exe")
                (bundle / "shell/busybox-source.tgz").write_bytes(b"wrong source archive")
                with self.assertRaisesRegex(ValueError, "pinned digest: busybox-source.tgz"):
                    windows.seal_bundle(bundle)
                (bundle / "shell/busybox-source.tgz").write_bytes(b"busybox-source.tgz")
                (bundle / "shell/git/LICENSE.txt").unlink()
                with self.assertRaisesRegex(ValueError, "Git runtime lacks its licence"):
                    windows.seal_bundle(bundle)
                (bundle / "shell/git/LICENSE.txt").write_bytes(b"MZfixture")
                manifest_path.unlink()
                with self.assertRaisesRegex(ValueError, "Git runtime manifest"):
                    windows.seal_bundle(bundle)
                manifest_path.write_text(json.dumps({**git_manifest, "entry": "../escape"}))
                with self.assertRaisesRegex(ValueError, "manifest escapes its root"):
                    windows.seal_bundle(bundle)
                manifest_path.write_text(json.dumps({**git_manifest, "sha256": "f" * 64}))
                with self.assertRaisesRegex(ValueError, "differs from its manifest"):
                    windows.seal_bundle(bundle)
                manifest_path.write_text(json.dumps(git_manifest))
                (bundle / "shell/git/extra.txt").write_text("extra")
                with self.assertRaisesRegex(ValueError, "runtime is incomplete"):
                    windows.seal_bundle(bundle)
                (bundle / "shell/git/extra.txt").unlink()
                with self.assertRaisesRegex(ValueError, "recovery helper"):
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

    def test_staged_packaging_scripts_bring_the_scripts_they_load_beside_themselves(self):
        # Beta 1.0.164's first build failed here: the shell script ran from the staged copy and
        # could not find webview2-sdk.ps1, which only existed in the checkout.
        import re
        root = Path(__file__).resolve().parents[2]
        staged = set(windows.PACKAGING_INPUTS)
        for name in windows.PACKAGING_INPUTS:
            if not name.endswith(".ps1") or name == "dev/release/build-windows-package.ps1":
                continue  # the package script itself runs from the checkout, not from the copy
            text = (root / name).read_text(encoding="utf-8")
            for loaded in re.findall(r"Join-Path \$PSScriptRoot '([\w.-]+\.(?:ps1|py))'", text):
                self.assertIn(f"dev/release/{loaded}", staged,
                              f"{name} loads {loaded} beside itself, so it must be staged with it")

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
                self.assertEqual((bundle / "card-runtime" / windows.EXPORT_ROUTES_BUNDLE).read_bytes(), windows.EXPORT_ROUTES.encode())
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




class WindowsRecoverySourceContract(unittest.TestCase):
    SOURCES = (
        ("platform/windows/src/WindowsLibraryRecovery.kt", "platform/windows"),
        ("device/windows/src/main/kotlin/com/mindtravel/reduction/desktop/WindowsLibraryRecovery.kt",
         "device/windows"),
        ("desktop/src/main/kotlin/com/mindtravel/reduction/desktop/WindowsLibraryRecovery.kt",
         "desktop"),
    )
    CLASS_ENTRY = "com/mindtravel/reduction/desktop/WindowsLibraryRecovery.class"

    def fixture(self, root, source, source_prefix):
        bundle = root / "bundle"
        (bundle / "lib").mkdir(parents=True)
        (bundle / "release-id.txt").write_text("synthetic-recovery-layout")
        # All four physical locations exist, including a current checkout marker.
        # Only the JAR's recorded path may choose the helper.
        for candidate, _ in self.SOURCES:
            path = root / candidate
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"unrecorded helper")
        (root / "platform/windows/build.gradle.kts").write_text("current checkout marker")
        content = b"recorded recovery helper\n"
        (root / source).write_bytes(content)
        hashes = {source: windows.digest(content), **relay_payload(bundle, source_prefix)}
        self.write_jar(bundle, hashes)
        return bundle, content, hashes

    @classmethod
    def write_jar(cls, bundle, hashes, compiled=True):
        manifest = "\n".join(f"{digest}  {name}" for name, digest in sorted(hashes.items())).encode()
        with ZipFile(bundle / "lib/desktop.jar", "w") as jar:
            jar.writestr("reduction-source-manifest.txt", manifest)
            jar.writestr("reduction-source-version.txt", windows.digest(manifest))
            if compiled:
                jar.writestr(cls.CLASS_ENTRY, b"synthetic compiled helper")

    def test_separated_desktop_host_owns_the_recorded_recovery_implementation(self):
        source = "app/desktop-host/src/host/LibraryRecovery.kt"
        entry = "com/mindtravel/reduction/app/desktophost/host/LibraryRecovery.class"
        with TemporaryDirectory() as directory:
            root = Path(directory)
            (root / source).parent.mkdir(parents=True)
            bundle, _, hashes = self.fixture(root, source, "platform/windows")
            with patch.object(windows, "REPO", root):
                with self.assertRaisesRegex(ValueError, "matching personal SQLite recovery helper"):
                    windows.seal_bundle(bundle)
                with ZipFile(bundle / "lib/desktop-host.jar", "w") as host:
                    host.writestr(entry, b"compiled recovery")
                windows.seal_bundle(bundle)
                receipt = json.loads((bundle / "release-manifest.json").read_text())
                self.assertEqual(windows.digest((bundle / "lib/desktop-host.jar").read_bytes()),
                                 receipt["files"]["lib/desktop-host.jar"])

    def test_host_flat_grouped_and_legacy_helpers_follow_the_jar_manifest(self):
        for source, prefix in self.SOURCES:
            with self.subTest(source=source), TemporaryDirectory() as directory:
                root = Path(directory)
                bundle, _, _ = self.fixture(root, source, prefix)
                with patch.object(windows, "REPO", root):
                    windows.seal_bundle(bundle)
                receipt = json.loads((bundle / "release-manifest.json").read_text())
                self.assertEqual(receipt["personalLibraryRecovery"], 1)
                self.assertEqual(receipt["publicRelayRecovery"], 1)
                if prefix == "platform/windows":
                    self.assertEqual(receipt["sourceLayout"], "standard-v1")
                else:
                    self.assertNotIn("sourceLayout", receipt)

    def test_wrong_recorded_bytes_are_not_masked_by_matching_other_locations(self):
        for source, prefix in self.SOURCES:
            with self.subTest(source=source), TemporaryDirectory() as directory:
                root = Path(directory)
                bundle, content, _ = self.fixture(root, source, prefix)
                with patch.object(windows, "REPO", root):
                    windows.seal_bundle(bundle)
                    original_receipt = (bundle / "release-manifest.json").read_bytes()
                    for alternative, _ in self.SOURCES:
                        (root / alternative).write_bytes(content)
                    (root / source).write_bytes(b"wrong selected helper")
                    with self.assertRaisesRegex(ValueError, "recovery helper"):
                        windows.seal_bundle(bundle)
                self.assertEqual((bundle / "release-manifest.json").read_bytes(), original_receipt)

    def test_missing_recorded_standard_source_never_uses_the_other_file(self):
        for source, prefix in self.SOURCES[:2]:
            with self.subTest(source=source), TemporaryDirectory() as directory:
                root = Path(directory)
                bundle, content, _ = self.fixture(root, source, prefix)
                for alternative, _ in self.SOURCES:
                    (root / alternative).write_bytes(content)
                (root / source).unlink()
                with patch.object(windows, "REPO", root), self.assertRaises(FileNotFoundError) as error:
                    windows.seal_bundle(bundle)
                self.assertEqual(Path(error.exception.filename), root / source)
                self.assertFalse((bundle / "release-manifest.json").exists())

    def test_both_standard_layouts_still_require_the_compiled_helper_class(self):
        for source, prefix in self.SOURCES[:2]:
            with self.subTest(source=source), TemporaryDirectory() as directory:
                root = Path(directory)
                bundle, _, hashes = self.fixture(root, source, prefix)
                self.write_jar(bundle, hashes, compiled=False)
                with patch.object(windows, "REPO", root), self.assertRaisesRegex(ValueError, "recovery helper"):
                    windows.seal_bundle(bundle)
                self.assertFalse((bundle / "release-manifest.json").exists())

    def test_unrelated_same_basename_is_not_a_runtime_recovery_helper(self):
        for source, prefix in self.SOURCES:
            with self.subTest(source=source), TemporaryDirectory() as directory:
                root = Path(directory)
                bundle, _, hashes = self.fixture(root, source, prefix)
                unrelated = "dev/build/fixtures/WindowsLibraryRecovery.kt"
                fixture = root / unrelated
                fixture.parent.mkdir(parents=True)
                fixture.write_bytes(b"package fixtures\nobject WindowsLibraryRecovery\n")
                hashes[unrelated] = windows.digest(fixture.read_bytes())
                self.write_jar(bundle, hashes)
                with patch.object(windows, "REPO", root):
                    windows.seal_bundle(bundle)
                    receipt = (bundle / "release-manifest.json").read_bytes()
                    self.assertEqual(json.loads(receipt)["personalLibraryRecovery"], 1)
                    # An unrelated same-name input cannot stand in for a missing
                    # runtime record or make mixed runtime layouts sealable.
                    for fault in ("missing-runtime", "cross-layout"):
                        with self.subTest(fault=fault):
                            invalid = dict(hashes)
                            invalid.pop(source)
                            if fault == "cross-layout":
                                other = next(path for path, owner in self.SOURCES if owner != prefix)
                                invalid[other] = windows.digest((root / other).read_bytes())
                            self.write_jar(bundle, invalid)
                            with self.assertRaisesRegex(ValueError, "recovery helper|Relay payload"):
                                windows.seal_bundle(bundle)
                            self.assertEqual((bundle / "release-manifest.json").read_bytes(), receipt)

    def test_two_recorded_standard_helper_paths_are_rejected(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            source, prefix = self.SOURCES[0]
            bundle, _, hashes = self.fixture(root, source, prefix)
            other = self.SOURCES[1][0]
            hashes[other] = windows.digest((root / other).read_bytes())
            self.write_jar(bundle, hashes)
            with patch.object(windows, "REPO", root), self.assertRaisesRegex(ValueError, "recovery helper"):
                windows.seal_bundle(bundle)
            self.assertFalse((bundle / "release-manifest.json").exists())


class WindowsResourceOwnershipContract(unittest.TestCase):
    def test_generated_panel_is_allowed_without_relaxing_renderer_source_ownership(self):
        renderer = "platform/desktop-common/card/renderer.js"
        panel = "superagent-panel/frame.html"
        layout = {"schemaVersion": 1, "assets": [
            {"url": "renderer.js", "source": renderer},
            {"url": panel, "source": "build/generated/" + panel},
        ]}
        generator = "dev/build/superagent-client/build.mjs"
        with patch.object(windows, "source_bytes", return_value=json.dumps(layout).encode()):
            self.assertIn(panel, windows.web_asset_sources({renderer: "digest", generator: "digest"}))
            with self.assertRaisesRegex(ValueError, "Compiled Web source is not recorded"):
                windows.web_asset_sources({generator: "digest"})

    def classpath(self, root, layout):
        library = root / "lib"
        library.mkdir()
        sources = {}
        resources = {}
        if layout == "legacy":
            sources["desktop/build.gradle.kts"] = b"legacy layout"
            sources["config/settings.json"] = b"legacy settings"
            resources["settings.json"] = ("desktop.jar", "config/settings.json")
        else:
            standard = layout in ("standard", "permissions")
            sources[("platform" if standard else "device") + "/windows/build.gradle.kts"] = b"layout"
            sources["dev/release/config/settings.json"] = b"settings of this build"
            sources["dev/release/config/model-plugins.json"] = b"catalog of this build"
            resources["release/settings.json"] = (
                "config.jar" if standard else "application.jar", "dev/release/config/settings.json")
            resources["release/model-plugins.json"] = (
                "api.jar" if standard else "application.jar", "dev/release/config/model-plugins.json")
            workflow = "plugin/skill/resources/workflow/" if standard else "plugin/core/src/jvmMain/resources/workflow/"
            if layout == "permissions":
                workflow = "runtime/permissions/resources/workflow/"
            sources[workflow + "tools.json"] = b"tools of this build"
            resources["workflow/tools.json"] = ("permissions.jar" if layout == "permissions" else "core.jar", workflow + "tools.json")
            skill = "plugin/skill/alphaxiv-research/SKILL.md"
            sources[skill] = b"research skill of this build"
            resources["workflow/skills/alphaxiv-research/SKILL.md"] = ("core.jar", skill)
            prompt = ("plugin/standard/chat/resources/prompts/workflow/assistant.txt" if standard
                      else "plugin/prompt/workflow/assistant.txt")
            sources[prompt] = b"assistant prompt of this build"
            resources["workflow/prompts/assistant.txt"] = ("core.jar", prompt)
            if standard:
                sources["plugin/skill/prompt-pack.json"] = json.dumps({
                    "schemaVersion": 1, "workflowPrompts": [{"name": "assistant", "source": prompt}]
                }).encode()
        for name, data in sources.items():
            file = root / name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(data)
        hashes = {name: windows.digest(data) for name, data in sources.items()}
        manifest = "\n".join(f"{value}  {name}" for name, value in hashes.items()).encode()
        jars = {"desktop.jar": {
            "reduction-source-manifest.txt": manifest,
            "reduction-source-version.txt": windows.digest(manifest).encode(),
        }}
        for resource, (owner, source) in resources.items():
            jars.setdefault(owner, {})[resource] = sources[source]
        for owner, entries in jars.items():
            self.write_jar(library / owner, entries)
        return library, jars, resources

    @staticmethod
    def write_jar(file, entries):
        with ZipFile(file, "w") as jar:
            for name, value in entries.items():
                jar.writestr(name, value)

    def verify(self, root, library):
        with ZipFile(library / "desktop.jar") as jar:
            return windows.verified_build(jar, library, root)

    def test_configuration_owners_follow_only_the_recorded_layout(self):
        for layout in ("permissions", "standard", "grouped", "legacy"):
            with self.subTest(layout=layout), TemporaryDirectory() as directory:
                root = Path(directory)
                library, _, _ = self.classpath(root, layout)
                version, hashes = self.verify(root, library)
                self.assertEqual(len(version), 64)
                self.assertIn("config/settings.json" if layout == "legacy" else
                              "dev/release/config/settings.json", hashes)

    def test_standard_resources_reject_wrong_missing_duplicate_or_changed_providers(self):
        for resource in ("release/settings.json", "release/model-plugins.json", "workflow/tools.json",
                         "workflow/prompts/assistant.txt", "workflow/skills/alphaxiv-research/SKILL.md"):
            for fault in ("wrong-owner", "missing", "duplicate", "changed"):
                with self.subTest(resource=resource, fault=fault), TemporaryDirectory() as directory:
                    root = Path(directory)
                    library, jars, resources = self.classpath(root, "standard")
                    owner, _ = resources[resource]
                    content = jars[owner][resource]
                    if fault == "wrong-owner":
                        # The previous application.jar owner must not be accepted for settings.
                        wrong = "application.jar" if owner == "config.jar" else "config.jar"
                        jars[owner].pop(resource)
                        jars.setdefault(wrong, {})[resource] = content
                    elif fault == "missing":
                        jars[owner].pop(resource)
                    elif fault == "duplicate":
                        jars["other.jar"] = {resource: content}
                    else:
                        jars[owner][resource] = b"different build"
                    for name, entries in jars.items():
                        self.write_jar(library / name, entries)
                    with self.assertRaisesRegex(ValueError, "configuration from another build" if fault == "changed"
                                                else "expects a single provider"):
                        self.verify(root, library)

    def test_grouped_settings_does_not_accept_the_new_owner(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            library, jars, _ = self.classpath(root, "grouped")
            content = jars["application.jar"].pop("release/settings.json")
            self.write_jar(library / "application.jar", jars["application.jar"])
            self.write_jar(library / "config.jar", {"release/settings.json": content})
            with self.assertRaisesRegex(ValueError, "expects a single provider in application.jar"):
                self.verify(root, library)

    def test_standard_configuration_requires_an_explicit_source_owner(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            library, jars, _ = self.classpath(root, "standard")
            manifest = jars["desktop.jar"]["reduction-source-manifest.txt"]
            manifest += b"\n" + windows.digest(b"unknown").encode() + b"  dev/release/config/other.json"
            jars["desktop.jar"]["reduction-source-manifest.txt"] = manifest
            jars["desktop.jar"]["reduction-source-version.txt"] = windows.digest(manifest).encode()
            jars["api.jar"]["release/other.json"] = b"unknown"
            for name, entries in jars.items():
                self.write_jar(library / name, entries)
            with self.assertRaisesRegex(ValueError, "Unowned release configuration input"):
                self.verify(root, library)

if __name__ == "__main__":
    unittest.main()
