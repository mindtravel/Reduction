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
            distribution.mkdir()
            entry = {"schema": 1,
                     "desktop": {"mainClass": "fixture.DesktopKt", "jar": "desktop-host.jar", "lib": "lib"}}
            entry_file = distribution / "entry-points.json"
            entry_file.write_text(json.dumps(entry), encoding="utf-8")
            bundle = root / "bundle"
            bundle.mkdir()
            windows.stage_program_files(bundle, distribution)
            self.assertEqual(json.loads((bundle / "entry-points.json").read_text()), entry)
            entry_file.write_text('{"schema": 2}', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "Unsupported entry points"):
                windows.stage_program_files(bundle, distribution)

    def test_package_seal_requires_a_real_compiled_shell(self):
        with TemporaryDirectory() as directory:
            bundle = Path(directory)
            with self.assertRaisesRegex(ValueError, "Missing compiled shell"):
                windows.seal_bundle(bundle, "beta")
            relay_payload(bundle)
            (bundle / "shell/ReductionPet.exe").write_bytes(b"bad")
            with self.assertRaisesRegex(ValueError, "Invalid compiled Windows shell"):
                windows.seal_bundle(bundle, "beta")

    def test_native_workspace_seal_requires_compiled_helper_and_pinned_dependencies(self):
        with TemporaryDirectory() as directory:
            bundle = Path(directory)
            relay_payload(bundle)
            (bundle / "lib").mkdir()
            with ZipFile(bundle / "lib/desktop.jar", "w"):
                pass
            files = {"platform/windows/native/workspace-command.cs": "recorded"}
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

            def source(hashes, name, root=None):
                return json.dumps(git_lock if name.endswith("git-shell.lock") else lock).encode()

            with patch.object(windows, "verified_build", return_value=("version", files)), \
                    patch.object(windows, "source_bytes", side_effect=source):
                with self.assertRaisesRegex(ValueError, "compiled Windows workspace supervisor"):
                    windows.seal_bundle(bundle, "beta")
                (bundle / "shell/ReductionWorkspace.exe").write_bytes(b"MZfixture")
                (bundle / "shell/busybox.exe").write_bytes(b"busybox.exe")
                (bundle / "shell/busybox-source.tgz").write_bytes(b"wrong source archive")
                with self.assertRaisesRegex(ValueError, "pinned digest: busybox-source.tgz"):
                    windows.seal_bundle(bundle, "beta")
                (bundle / "shell/busybox-source.tgz").write_bytes(b"busybox-source.tgz")
                (bundle / "shell/git/LICENSE.txt").unlink()
                with self.assertRaisesRegex(ValueError, "Git runtime lacks its licence"):
                    windows.seal_bundle(bundle, "beta")
                (bundle / "shell/git/LICENSE.txt").write_bytes(b"MZfixture")
                manifest_path.unlink()
                with self.assertRaisesRegex(ValueError, "Git runtime manifest"):
                    windows.seal_bundle(bundle, "beta")
                manifest_path.write_text(json.dumps({**git_manifest, "entry": "../escape"}))
                with self.assertRaisesRegex(ValueError, "manifest escapes its root"):
                    windows.seal_bundle(bundle, "beta")
                manifest_path.write_text(json.dumps({**git_manifest, "sha256": "f" * 64}))
                with self.assertRaisesRegex(ValueError, "differs from its manifest"):
                    windows.seal_bundle(bundle, "beta")
                manifest_path.write_text(json.dumps(git_manifest))
                (bundle / "shell/git/extra.txt").write_text("extra")
                with self.assertRaisesRegex(ValueError, "runtime is incomplete"):
                    windows.seal_bundle(bundle, "beta")
                (bundle / "shell/git/extra.txt").unlink()
                with self.assertRaisesRegex(ValueError, "recovery helper"):
                    windows.seal_bundle(bundle, "beta")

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
        layout = windows.layout
        export_routes = layout.export_routes
        with TemporaryDirectory() as directory:
            temp = Path(directory)
            checkout = temp / "checkout"
            bundle = temp / "package/bundle"
            renderer = temp / "sealed"
            paths = (
                export_routes,
                *(f"platform/windows/{name}" for name in windows.SHELL_FILES),
                *(layout.native_source(name) for name in windows.NATIVE_INPUTS),
                "platform/windows/install-package.ps1",
                *(f"app/desktop-host/card/{name}" for name in windows.CARD_FILES),
                *(f"app/desktop-host/card/render/{name}" for name in windows.RENDER_INPUTS),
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
                with ZipFile(library / "config.jar", "w") as jar:
                    jar.writestr("release/" + config_path.removeprefix("dev/release/config/"), config)

            write_jar(config_data)
            with patch.object(windows, "REPO", checkout), ZipFile(jar_file) as jar:
                windows.stage_build_inputs(bundle, jar, renderer)
                self.assertEqual((bundle / "card-runtime" / windows.EXPORT_ROUTES_BUNDLE).read_bytes(), export_routes.encode())
                worker = "app/desktop-host/card/files.py"
                (checkout / worker).write_bytes(b"new version of worker")
                self.assertEqual((bundle / "card-runtime/desktop/card/files.py").read_bytes(), worker.encode())
                with self.assertRaisesRegex(ValueError, "package input disagree: app/desktop-host/card/files.py"):
                    windows.stage_build_inputs(bundle, jar, renderer)
            write_jar(b"configuration from a different version")
            with ZipFile(jar_file) as jar:
                with self.assertRaisesRegex(ValueError, "configuration from another build"):
                    windows.verified_build(jar, bundle / "lib")
            write_jar(config_data)
            with ZipFile(bundle / "lib/other.jar", "w") as duplicate:
                duplicate.writestr("release/settings.json", config_data)
            with ZipFile(jar_file) as jar:
                with self.assertRaisesRegex(ValueError, "expects a single provider in config.jar"):
                    windows.verified_build(jar, bundle / "lib")




class WindowsRecoverySourceContract(unittest.TestCase):
    SOURCE = "app/desktop-host/src/host/LibraryRecovery.kt"
    ENTRY = "com/mindtravel/reduction/app/desktophost/host/LibraryRecovery.class"

    def fixture(self, root, compiled=True):
        bundle = root / "bundle"
        (bundle / "lib").mkdir(parents=True)
        (bundle / "release-id.txt").write_text("synthetic-recovery")
        (root / self.SOURCE).parent.mkdir(parents=True)
        content = b"recorded recovery helper\n"
        (root / self.SOURCE).write_bytes(content)
        hashes = {self.SOURCE: windows.digest(content), **relay_payload(bundle)}
        manifest = "\n".join(f"{digest}  {name}" for name, digest in sorted(hashes.items())).encode()
        with ZipFile(bundle / "lib/desktop.jar", "w") as jar:
            jar.writestr("reduction-source-manifest.txt", manifest)
            jar.writestr("reduction-source-version.txt", windows.digest(manifest))
        if compiled:
            with ZipFile(bundle / "lib/desktop-host.jar", "w") as host:
                host.writestr(self.ENTRY, b"compiled recovery")
        return bundle

    def test_desktop_host_owns_the_recorded_recovery_implementation(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            bundle = self.fixture(root)
            with patch.object(windows, "REPO", root):
                windows.seal_bundle(bundle, "beta")
            receipt = json.loads((bundle / "release-manifest.json").read_text())
            self.assertEqual(receipt["personalLibraryRecovery"], 1)
            self.assertEqual(windows.digest((bundle / "lib/desktop-host.jar").read_bytes()),
                             receipt["files"]["lib/desktop-host.jar"])

    def test_seal_requires_the_compiled_helper_class(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            bundle = self.fixture(root, compiled=False)
            with patch.object(windows, "REPO", root), \
                    self.assertRaisesRegex(ValueError, "matching personal SQLite recovery helper"):
                windows.seal_bundle(bundle, "beta")
            self.assertFalse((bundle / "release-manifest.json").exists())

    def test_changed_helper_source_is_rejected(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            bundle = self.fixture(root)
            (root / self.SOURCE).write_bytes(b"another generation")
            with patch.object(windows, "REPO", root), self.assertRaises(ValueError):
                windows.seal_bundle(bundle, "beta")
            self.assertFalse((bundle / "release-manifest.json").exists())


class WindowsResourceOwnershipContract(unittest.TestCase):
    def classpath(self, root, layout):
        library = root / "lib"
        library.mkdir()
        sources = {}
        resources = {}
        sources["platform/windows/build.gradle.kts"] = b"layout"
        sources["dev/release/config/settings.json"] = b"settings of this build"
        sources["dev/release/config/model-plugins.json"] = b"catalog of this build"
        resources["release/settings.json"] = ("config.jar", "dev/release/config/settings.json")
        resources["release/model-plugins.json"] = ("api.jar", "dev/release/config/model-plugins.json")
        workflow = ("runtime/permissions/resources/workflow/" if layout == "permissions"
                    else "plugin/skill/resources/workflow/")
        sources[workflow + "tools.json"] = b"tools of this build"
        resources["workflow/tools.json"] = ("permissions.jar" if layout == "permissions" else "core.jar", workflow + "tools.json")
        skill = "plugin/skill/alphaxiv-research/SKILL.md"
        sources[skill] = b"research skill of this build"
        resources["workflow/skills/alphaxiv-research/SKILL.md"] = ("core.jar", skill)
        prompt = "plugin/standard/chat/resources/prompts/workflow/assistant.txt"
        sources[prompt] = b"assistant prompt of this build"
        resources["workflow/prompts/assistant.txt"] = ("core.jar", prompt)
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
        for layout in ("permissions", "standard"):
            with self.subTest(layout=layout), TemporaryDirectory() as directory:
                root = Path(directory)
                library, _, _ = self.classpath(root, layout)
                version, hashes = self.verify(root, library)
                self.assertEqual(len(version), 64)
                self.assertIn("dev/release/config/settings.json", hashes)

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
