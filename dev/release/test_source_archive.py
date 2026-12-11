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

from source_archive import (LEGACY_ROOT_FILES, ROOT_FILES, inventory, selected, source_paths,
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

    def test_ci_archive_preserves_the_selected_worktree_bytes_and_modes(self):
        android = "device/android"
        model_names = [f"{android}/libs/sherpa-onnx-arm64.aar", f"{android}/src/main/assets/vad/silero_vad.onnx"]
        for group in ("kws", "kws-en"):
            model_names.extend(f"{android}/src/main/assets/{group}/{name}" for name in
                               ("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt", "keywords.txt"))
        models = {
            name: (f"synthetic model {index}\n".encode() if name.endswith(".txt")
                   else f"synthetic model {index}\r\n".encode() + b"\0")
            for index, name in enumerate(model_names)
        }
        tracked_source = "shared/application/src/main/Existing.kt"
        deleted_source = f"{android}/src/main/Deleted.kt"
        workflow = ".github/workflows/verify-release.yml"
        tracked = {
            workflow: b"name: Verify fixture\n",
            tracked_source: b"committed\n",
            deleted_source: b"deleted\n",
            ".gitignore": b"ignored-fixture.cjs\n" + "".join(f"/{name}\n" for name in models).encode(),
            "dev/checks/support/ignored-fixture.cjs": b"force-tracked ignored fixture",
            "dev/verification/old-evidence/result.json": b"historical notes",
            "verification/before-relocation/build.log": b"historical log",
            "dev/release/config/auth.json": b'{"password":"fixture-only"}',
            "local.env": b"EXAMPLE_SECRET=fixture-only\n",
            "dev/checks/shared/web/screenshots/trial.json": b"generated output",
        }
        for name, content in tracked.items():
            self.write(name, content)
        self.commit()
        (self.repo / deleted_source).unlink()
        dirty_source = b"working copy\r\n"
        self.write(tracked_source, dirty_source, mode=0o755)

        untracked = {
            "docs/plugin/standard/cards/format/copy-selection.md": (b"# CARD source-bound copy\n", 0o644),
            "docs/overview/architecture.md": (b"# Standard architecture\n", 0o644),
            "docs/plugin/standard/chat/chat-stream-recovery.md": (b"# Chat stream recovery state contract\n", 0o644),
            "docs/plugin/standard/chat/attachments.md": (b"# AF01-AF08 original attachment state contract\n", 0o644),
            ".gitattributes": (b"plugin/standard/cards/ui/card-write-contract.js text eol=lf\n", 0o644),
            "services/account/deploy/publish-proxy.py": (b"# Release metadata route helper\n", 0o644),
            "dev/release/public_projection.py": (b"# Approved public projection\n", 0o644),
            "dev/release/publish-routes.py": (b"# Reviewed exact route deployment\n", 0o644),
            "dev/deploy/proxy_config.py": (b"# Neutral proxy transaction\n", 0o644),
            "docs/dev/release-downloads.md": (b"# Publication state machine\n", 0o644),
            "docs/dev/release-boundary.md": (b"# Exact route state machine\n", 0o644),
            "docs/platform/android/ssh-transport.md": (b"# SSH transport states\n", 0o644),
            "docs/platform/android/computer-connection.md": (b"# Computer readiness states\n", 0o644),
            "dev/checks/device/android/ssh-transport.mjs": (b"// SSH trace adapter\n", 0o644),
            "dev/checks/device/android/computer-connection-contract.mjs": (b"// Readiness trace adapter\n", 0o644),
            "device/windows/public-sync/README.md": (b"# Relay owner lifecycle\n", 0o644),
            "dev/checks/device/windows/relay-lifecycle.mjs": (b"// Relay trace verifier\n", 0o644),
            f"{android}/src/main/Added.kt": (b"new device source\r\n", 0o644),
            "dev/release/verify-extra.py": (b"#!/usr/bin/env python3\r\n", 0o755),
            "dev/release/windows-runtime-requirements.txt": (b"fixture-runtime==1\r\n", 0o644),
            "dev/checks/device/windows/windows-contracts.ps1": (b"exit 0\r\n", 0o644),
            "dev/checks/device/windows/checks.json": (b"[]\r\n", 0o644),
            "dev/checks/package-lock.json": (b"{}\r\n", 0o644),
            "dev/checks/package.json": (b"{}\r\n", 0o644),
            "dev/checks/dev/build/catalog.test.mjs": (b"// build-tool regression\n", 0o644),
            "dev/checks/support/model/model.mjs": (b"// shared trace verifier\n", 0o644),
            "dev/checks/integration/journey.mjs": (b"// cross-owner fixture\n", 0o644),
            "plugin/model/build.gradle.kts": (b"// isolated model module\n", 0o644),
            "plugin/model/src/main/kotlin/Adapter.kt": (b"// provider adapter\n", 0o644),
            "plugin/harness/build.gradle.kts": (b"// isolated harness module\n", 0o644),
            "plugin/core/src/jvmMain/kotlin/ModelPort.kt": (b"// provider-neutral contract\n", 0o644),
            "dev/checks/shared/web/README.md": (b"# Browser checks\n", 0o644),
            "shared/web/contracts/bridge-contract.ts": (b"export const methods = {};\n", 0o644),
            "docs/plugin/standard/chat/chat-composer.md": (b"# Chat composer contract\n", 0o644),
            "docs/platform/windows/pen-annotation.md": (b"# Pen annotation contract\n", 0o644),
            "docs/plugin/harness/harness-loop-contract.md": (b"# Assistant tool rounds\n", 0o644),
            "docs/plugin/harness/model-harness-protocol.md": (b"# Model permission contract\n", 0o644),
            "docs/plugin/model/model-harness-boundary.md": (b"# Model and harness boundary\n", 0o644),
            "docs/plugin/standard/settings/model-resolution.md": (b"# Model settings resolution\n", 0o644),
            "docs/data/storage/card-management.md": (b"# Native card save contract\n", 0o644),
            "docs/plugin/standard/cards/card-lookup.md": (b"# Card lookup contract\n", 0o644),
            "docs/overview/agent-workflow.md": (b"# Work order lifecycle\n", 0o644),
            "dev/checks/shared/web/design-baselines/narrow-classic-send-control.png":
                (b"\x89PNG\r\n\x1a\nfixture", 0o644),
            ".github/workflows/extra-check.yml": (b"name: Extra fixture\r\n", 0o644),
        }
        for name, (worktree, _) in untracked.items():
            self.write(name, worktree)
        for name, data in models.items():
            self.write(name, data)
            self.git("check-ignore", "--", name)
        for name in (
            "dev/checks/device/windows/ignored-fixture.cjs",
            "dev/checks/node_modules/vendor/index.js",
            "dev/checks/dev/build/build/generated.js",
            "dev/checks/dev/build/node_modules/vendor/index.js",
            "dev/checks/dev/build/screenshots/last.png",
            "dev/checks/support/browser/evidence/report.json",
            "dev/checks/integration/evidence/report.json",
            "dev/checks/device/windows/screenshots/last.png",
            "dev/verification/unsaved-result.json",
            "docs/plugin/standard/chat/unrelated-draft.md",
            f"{android}/src/main/assets/local.properties",
        ):
            self.write(name, b"synthetic excluded input\n")

        expected = {name: (content, 0o644) for name, content in {**self.definitions, **models}.items()}
        expected[workflow] = (tracked[workflow], 0o644)
        expected[tracked_source] = (dirty_source, 0o644)
        expected.update(untracked)

        # The JAR lists a subset of the shared inputs. The internal builder has no JAR when it freezes them.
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
        self.commit()  # Even indexed included-build outputs and local settings stay excluded.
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
        cases = {
            "private": "dev/release/config/auth.json",
            "historical": "dev/verification/historical.json",
            "ignored": "dev/checks/device/windows/ignored-fixture.cjs",
        }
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

    def test_retained_root_files_exist_and_are_selected(self):
        self.assertEqual(sorted(name for name in ROOT_FILES if not (ROOT / name).is_file()), [])
        self.assertEqual(sorted(name for name in ROOT_FILES if not selected(name)), [])
        self.assertEqual(LEGACY_ROOT_FILES, {
            "build.sh", "desktop.sh", "version.properties", "device/android/build.gradle.kts"})
        self.assertEqual(sorted(name for name in LEGACY_ROOT_FILES if not selected(name)), [])

    def test_windows_check_runner_and_its_check_list_are_frozen(self):
        for name in ("dev/checks/platform/windows/windows-contracts.ps1",
                     "dev/checks/platform/windows/checks.json"):
            with self.subTest(name=name):
                self.assertTrue((ROOT / name).is_file())
                self.assertTrue(selected(name))

    def test_every_prompt_catalog_body_is_frozen(self):
        # ModelText loads the catalog at class initialization. A body missing from the frozen
        # source fails every test that touches a tool, so every catalog byte is release input.
        catalog = json.loads((ROOT / "runtime/api/resources/prompts/catalog/catalog.json")
                             .read_text(encoding="utf-8"))
        for row in catalog["entries"]:
            name = "runtime/api/resources/prompts/catalog/" + row["file"]
            with self.subTest(id=row["id"]):
                self.assertTrue((ROOT / name).is_file())
                self.assertTrue(selected(name), name)

    def test_the_document_the_tool_step_check_reads_is_frozen(self):
        # BetaToolStepsTest verifies its traces against the state diagram in this document;
        # without it the frozen gate fails where the checkout passes.
        self.assertTrue(selected("docs/plugin/harness/superagent-beta.md"))

    def test_every_module_gradle_registers_is_frozen(self):
        # settings.gradle.kts registers a module wherever a build file exists; the frozen
        # source must carry every one of them or the frozen build cannot resolve its projects.
        listed = source_paths(ROOT)
        builds = [name for name in listed if PurePosixPath(name).name in ("build.gradle.kts", "build.gradle")
                  and not name.startswith("archive/")]
        self.assertGreater(len(builds), 40)
        self.assertEqual(sorted(name for name in builds if not selected(name)), [])

    def test_release_hooks_travel_with_the_frozen_source(self):
        # The lock test runs the shipped hook against a fixture repository. Without these
        # files the frozen snapshot could only skip that test, so they must be in the source.
        for name in (".githooks/pre-commit", ".githooks/pre-push"):
            with self.subTest(name=name):
                self.assertTrue((ROOT / name).is_file())
                self.assertTrue(selected(name))
                self.assertIn(name, source_paths(ROOT))

    def test_snapshot_walk_lists_only_selected_regular_files(self):
        # A snapshot is not a git checkout, so the tests enumerate it by walking. The
        # production `runtime/` namespace must survive that walk while build output does not.
        snapshot = self.root / "snapshot"
        for name, data in (("runtime/loading/src/Kept.kt", b"kept"),
                           ("archive/old/Old.kt", b"old"),
                           ("build/Generated.kt", b"build"),
                           (".githooks/pre-commit", b"hook")):
            path = snapshot / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        self.assertEqual(source_paths(snapshot), [".githooks/pre-commit", "runtime/loading/src/Kept.kt"])

    def test_retained_root_files_enter_the_frozen_archive(self):
        retained = ROOT_FILES | LEGACY_ROOT_FILES
        for name in retained:
            self.write(name, b"retained fixture\n")
        records = inventory(self.repo)
        archive = self.root / "root-files/source.tar"
        archive.parent.mkdir(parents=True)
        write_source_archive(self.repo, archive, records)
        members = self.members(archive)
        self.assertEqual(sorted(retained - set(members)), [])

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
