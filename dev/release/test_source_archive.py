import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import tarfile
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

from source_archive import (MODEL_INPUTS, inventory, manifest_paths, selected, source_paths,
                            unpack_source, write_ci_inputs, write_source_archive)


ROOT = Path(__file__).resolve().parents[2]


class SourceArchiveTest(unittest.TestCase):
    maxDiff = None
    definitions = {
        "settings.gradle.kts": b'rootProject.name = "fixture"\n',
        "dev/release/version.properties": b"versionName=1.0.0\nversionCode=1\n",
    }

    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.repo = self.root / "repo"
        self.repo.mkdir()
        self.git("init", "--quiet", "-b", "main")
        self.git("config", "core.autocrlf", "false")
        self.git("config", "core.hooksPath", os.devnull)
        for name, content in self.definitions.items():
            self.write(name, content)

    def git(self, *arguments):
        subprocess.run(["git", *arguments], cwd=self.repo, check=True, capture_output=True)

    def commit(self):
        self.git("add", "--force", ".")
        self.git("-c", "user.name=fixture", "-c", "user.email=fixture@localhost",
                 "-c", "commit.gpgSign=false", "commit", "--quiet", "-m", "baseline")

    def write(self, name, data, mode=0o644):
        path = self.repo / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        path.chmod(mode)

    def make_distribution(self, inputs, distribution=None):
        distribution = distribution or self.root / "distribution"
        (distribution / "lib").mkdir(parents=True)
        manifest = b"\n".join(
            hashlib.sha256(data).hexdigest().encode() + b"  " + name.encode()
            for name, data in inputs.items()
        )
        with ZipFile(distribution / "lib/desktop.jar", "w") as jar:
            jar.writestr("reduction-source-manifest.txt", manifest)
        return distribution, manifest

    def members(self, file):
        with tarfile.open(file) as archive:
            members = archive.getmembers()
            self.assertTrue(all(member.isfile() for member in members))
            self.assertEqual(len(members), len({member.name for member in members}))
            return {member.name: (archive.extractfile(member).read(), member.mode) for member in members}

    def test_ci_archive_preserves_the_worktree_bytes_and_modes(self):
        android = "platform/android"
        model_names = [f"{android}/libs/sherpa-onnx-arm64.aar", f"{android}/resources/assets/vad/silero_vad.onnx"]
        models = {name: f"synthetic model {index}\r\n".encode() + b"\0" for index, name in enumerate(model_names)}
        ignore = (b"ignored-fixture.cjs\nnode_modules/\nbuild/\n!/dev/build/\nlocal.env\n"
                  + "".join(f"/{name}\n" for name in models).encode())
        tracked_source, deleted_source = "runtime/api/src/Existing.kt", f"{android}/src/Deleted.kt"
        tracked = {
            ".gitignore": ignore,
            ".github/workflows/verify-release.yml": b"name: Verify fixture\n",
            "docs/plugin/harness/superagent-beta.md": b"# A document a check reads\n",
            tracked_source: b"committed\n",
            deleted_source: b"deleted\n",
        }
        for name, content in tracked.items():
            self.write(name, content)
        self.commit()
        (self.repo / deleted_source).unlink()
        dirty_source = b"working copy\r\n"
        self.write(tracked_source, dirty_source, mode=0o755)
        untracked = {
            ".gitattributes": (b"*.js text eol=lf\n", 0o644),
            f"{android}/src/Added.kt": (b"new device source\r\n", 0o644),
            "dev/release/verify-extra.py": (b"#!/usr/bin/env python3\r\n", 0o755),
            "dev/build/build-android.sh": (b"exit 0\n", 0o755),
            "dev/checks/package.json": (b"{}\r\n", 0o644),
        }
        for name, (worktree, _) in untracked.items():
            self.write(name, worktree)
        for name, data in models.items():
            self.write(name, data)
            self.git("check-ignore", "--", name)
        for name in ("dev/checks/ignored-fixture.cjs", "dev/checks/node_modules/vendor/index.js",
                     "runtime/api/build/Generated.kt", "dev/local.env"):
            self.write(name, b"synthetic excluded input\n")
            self.git("check-ignore", "--", name)

        expected = {name: (content, 0o644) for name, content in {**self.definitions, **models, **tracked}.items()}
        del expected[deleted_source]
        expected[tracked_source] = (dirty_source, 0o644)
        expected.update(untracked)
        distribution, manifest = self.make_distribution({**self.definitions, model_names[0]: models[model_names[0]]})
        ci = self.root / "ci"
        write_ci_inputs(self.repo, distribution, ci)
        self.assertEqual(self.members(ci / "source.tar"), expected)
        receipt = json.loads((ci / "inputs.json").read_text())
        self.assertEqual(receipt["sourceVersion"], hashlib.sha256(manifest).hexdigest())
        for archive_name in ("source.tar", "desktop.tar"):
            self.assertEqual(receipt[archive_name], hashlib.sha256((ci / archive_name).read_bytes()).hexdigest())

    def test_rejects_changed_and_missing_compiled_inputs(self):
        source = "shared/application/src/main/Compiled.kt"
        data = b"compiled\r\n"
        self.write(source, data)
        distribution, manifest = self.make_distribution({**self.definitions, source: data})
        frozen = self.root / "frozen"
        write_ci_inputs(self.repo, distribution, frozen)
        self.assertEqual(self.members(frozen / "source.tar")[source], (data, 0o644))
        self.assertEqual(json.loads((frozen / "inputs.json").read_text())["sourceVersion"],
                         hashlib.sha256(manifest).hexdigest())

        # A line-ending-only edit still invalidates the compiled JAR's input hash.
        self.write(source, b"compiled\n")
        with self.assertRaisesRegex(ValueError, "changed after compilation: " + re.escape(source)):
            write_ci_inputs(self.repo, distribution, self.root / "changed")
        (self.repo / source).unlink()
        with self.assertRaisesRegex(ValueError, re.escape(source)):
            write_ci_inputs(self.repo, distribution, self.root / "missing")

    def test_relocated_build_owner_and_version_survive_capture_without_generated_outputs(self):
        production = {
            "settings.gradle.kts": self.definitions["settings.gradle.kts"],
            "dev/release/version.properties": self.definitions["dev/release/version.properties"],
            "platform/android/build.gradle.kts": b"// current Android owner\n",
            "dev/build/gradle/build.gradle.kts": b"// included build\n",
            "dev/build/gradle/settings.gradle.kts": b"// included build settings\n",
            "dev/build/gradle/src/main/kotlin/BuildInputs.kt": b"// source ownership checks\n",
            "dev/build/gradle/wrapper/gradle-wrapper.properties": b"distributionUrl=synthetic\n",
            "dev/build/gradle/wrapper/gradle-wrapper.jar": b"\0synthetic wrapper binary\r\n",
            "plugin/harness/superagent/runtime/build.gradle.kts": b"// execution runtime\n",
            "plugin/harness/superagent/runtime/src/Store.kt": b"// source\n",
            "tests/plugin/harness/superagent/core/fixtures/replay.json": b"{}\n",
            "tests/plugin/harness/superagent/runtime/test/StoreTest.kt": b"// test\n",
            "gradlew": b"#!/bin/sh\nexec synthetic-wrapper\n",
            "gradlew.bat": b"@echo synthetic-wrapper\r\n",
            "dev/build/build-android.sh": b"#!/bin/sh\nexit 0\n",
            "dev/maintenance/start-wsl.sh": b"#!/bin/sh\nexit 0\n",
            ".gitignore": b"build/\n!/dev/build/\n.gradle/\n.kotlin/\nruntime-data/\n/dev/local/\n",
        }
        excluded = (
            "dev/build/gradle/build/libs/build-logic.jar",
            "dev/build/gradle/build/generated/Generated.kt",
            "dev/build/gradle/.gradle/build-state.bin",
            "dev/build/gradle/.kotlin/compiler-state.bin",
            "plugin/harness/superagent/runtime/build/state.json",
            "tests/plugin/harness/superagent/runtime/runtime-data/state.json",
            "dev/local/fixture.json",
            "dev/local/local.env",
            "dev/local/keystore.properties",
            "dev/local/keystore/fixture.jks",
        )
        for name, content in production.items():
            self.write(name, content)
        for name in excluded:
            self.write(name, b"synthetic excluded bytes")
        self.commit()  # Ignored paths stay out even when something force-added them to the index.
        records = inventory(self.repo)
        self.assertEqual(set(records), set(production))
        distribution, manifest = self.make_distribution(production)
        frozen = self.root / "relocated"
        write_ci_inputs(self.repo, distribution, frozen)
        expected = {name: (data, 0o755 if name == "gradlew" or name.endswith(".sh") else 0o644)
                    for name, data in production.items()}
        self.assertEqual(self.members(frozen / "source.tar"), expected)
        receipt = json.loads((frozen / "inputs.json").read_text())
        self.assertEqual(receipt["sourceVersion"], hashlib.sha256(manifest).hexdigest())
        restored = self.root / "gitless-relocated"
        unpack_source(frozen / "source.tar", restored, receipt["source.tar"])
        self.assertFalse((restored / "version.properties").exists())
        for name, content in production.items():
            self.assertEqual((restored / name).read_bytes(), content)
        for name in excluded:
            self.assertFalse((restored / name).exists())
        wrapper = "dev/build/gradle/wrapper/gradle-wrapper.jar"
        self.write(wrapper, b"changed wrapper")
        with self.assertRaisesRegex(ValueError, "Build input changed after compilation: " + re.escape(wrapper)):
            write_ci_inputs(self.repo, distribution, self.root / "changed-wrapper")

    def test_ignored_current_version_cannot_fall_back_to_a_stale_root_version(self):
        self.write("dev/release/version.properties", self.definitions["dev/release/version.properties"])
        self.write(".gitignore", b"/dev/release/version.properties\n")
        with self.assertRaisesRegex(ValueError, "Incomplete Reduction sources"):
            inventory(self.repo)

    def test_trace_cannot_add_excluded_files(self):
        self.write(".gitignore", b"ignored-fixture.cjs\n")
        cases = {"ignored": "dev/checks/device/windows/ignored-fixture.cjs"}
        for case, name in cases.items():
            with self.subTest(name=name):
                data = b'{"fixture":"excluded even when mentioned by the JAR"}'
                self.write(name, data)
                if case == "ignored":
                    self.git("check-ignore", "--", name)
                else:
                    self.git("add", "--force", "--", name)
                distribution, _ = self.make_distribution({name: data}, self.root / case)
                output = self.root / (case + "-frozen")
                with self.assertRaises(ValueError):
                    write_ci_inputs(self.repo, distribution, output)
                self.assertFalse((output / "inputs.json").exists())

    def test_legacy_trace_keeps_the_exact_sealed_entry_names(self):
        legacy = {"build.sh": b"original Android build", "desktop.sh": b"original WSL host"}
        self.definitions = {**self.definitions, ".gitignore": b"/scripts/\n"}
        self.write(".gitignore", b"/scripts/\n")
        for name, content in legacy.items():
            self.write(name, content)
        self.commit()
        self.write("scripts/build-android.sh", b"relocated Android build")
        self.write("scripts/start-wsl.sh", b"relocated WSL host")
        distribution, manifest = self.make_distribution(legacy)
        ci = self.root / "frozen"
        write_ci_inputs(self.repo, distribution, ci)
        expected = {name: (data, 0o644) for name, data in self.definitions.items()}
        expected.update({name: (data, 0o755) for name, data in legacy.items()})
        archive = ci / "source.tar"
        self.assertEqual(self.members(archive), expected)
        receipt = json.loads((ci / "inputs.json").read_text())
        self.assertEqual(receipt["sourceVersion"], hashlib.sha256(manifest).hexdigest())
        restored = self.root / "restored-legacy"
        restored.mkdir()
        unpack_source(archive, restored, receipt["source.tar"])
        for name, (data, _) in expected.items():
            self.assertEqual((restored / name).read_bytes(), data)
        self.assertFalse((restored / "scripts").exists())

        self.write("build.sh", b"changed old entry")
        self.write("scripts/build-android.sh", legacy["build.sh"])
        with self.assertRaisesRegex(ValueError, "Build input changed after compilation: build.sh"):
            write_ci_inputs(self.repo, distribution, self.root / "rejected")

    def test_the_frozen_source_is_exactly_what_git_tracks(self):
        # No list decides what counts as source. A check that reads a tracked file finds it in
        # the frozen tree too, so the gate cannot pass in the checkout and fail in the snapshot.
        # Any path at all, including ones no rule ever named, is source once git tracks it.
        self.write(".gitignore", b"ignored/\n")
        names = ["docs/anything/new-design.md", "runtime/api/resources/prompts/catalog/runtime/x.txt",
                 "some/new/top-level/file.bin", ".githooks/pre-commit", "dev/build/tool.mjs"]
        for name in names:
            self.write(name, b"tracked\n")
        self.write("ignored/local.json", b"local\n")
        self.commit()
        self.write("untracked/but-not-ignored.txt", b"new\n")
        tracked = {name for name in subprocess.check_output(
            ["git", "ls-files", "-z"], cwd=self.repo).decode("utf-8").split("\0") if name}
        self.assertTrue(set(names) <= tracked)
        self.assertEqual(set(inventory(self.repo)),
                         (tracked - {"ignored/local.json"}) | {"untracked/but-not-ignored.txt"})

    def test_snapshot_walk_lists_only_selected_regular_files(self):
        # A snapshot is not a git checkout, so the tests enumerate it by walking. The
        # production `runtime/` namespace must survive that walk while build output does not.
        snapshot = self.root / "snapshot"
        for name, data in (("runtime/loading/src/Kept.kt", b"kept"),
                           ("dev/build/assemble.mjs", b"tracked build tool"),
                           ("app/x/build/Generated.kt", b"build"),
                           ("dev/checks/node_modules/pkg/index.js", b"installed"),
                           (".githooks/pre-commit", b"hook")):
            path = snapshot / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        self.assertEqual(source_paths(snapshot),
                         [".githooks/pre-commit", "dev/build/assemble.mjs", "runtime/loading/src/Kept.kt"])

    def test_source_manifest_covers_data_sources_and_unregistered_production_files(self):
        # The old hand-written include list matched `data/*/src/**`, never the real `data/src/**`,
        # so Android source was missing from the installed fingerprint. The manifest now lists
        # every production source git tracks, so a new path needs no registration.
        self.assertIn("data/src/files/RecordingFiles.kt", manifest_paths(ROOT))
        self.assertNotIn("dev/release/config/products.json", manifest_paths(ROOT))
        snapshot = self.root / "manifest-snapshot"
        names = ("data/src/files/RecordingFiles.kt", "runtime/x/src/New.kt", "runtime/x/build/Generated.kt",
                 "docs/ignored.md", "dev/checks/ignored.mjs", "app/desktop-host/test/IgnoredTest.kt")
        for name in names:
            path = snapshot / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("fixture\n", encoding="utf-8")
        selected = manifest_paths(snapshot)
        self.assertIn(names[0], selected)
        self.assertIn(names[1], selected)
        self.assertEqual([name for name in names[2:] if name in selected], [])

    def test_current_account_sources_and_process_documents_are_frozen(self):
        required = {}
        for directory in ("services/account", "docs/overview", "docs/dev"):
            for path in sorted((ROOT / directory).rglob("*")):
                if path.is_file() and not path.is_symlink():
                    name = path.relative_to(ROOT).as_posix()
                    if selected(name):
                        required[name] = f"fixture {name}\n".encode()
        for name, data in required.items():
            self.write(name, data)
        records = inventory(self.repo)
        archive = self.root / "account/source.tar"
        archive.parent.mkdir(parents=True)
        write_source_archive(self.repo, archive, records)
        members = self.members(archive)
        self.assertEqual(sorted(set(required) - set(members)), [])
        for name in (
            "services/account/main.go", "services/account/http.go", "services/account/go.mod",
            "services/account/go.sum", "services/account/account_test.go",
            "services/account/deploy/prepare-host.py", "services/account/deploy/reduction-account.service",
            "docs/overview/architecture.md", "docs/overview/engineering-contracts.md",
            "docs/dev/DEVELOPMENT.md", "docs/dev/release-workflow.md",
        ):
            self.assertIn(name, members)


if __name__ == "__main__":
    unittest.main()
