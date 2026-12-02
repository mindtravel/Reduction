import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

from source_archive import inventory, unpack_source, write_ci_inputs, write_source_archive


class SourceArchiveTest(unittest.TestCase):
    maxDiff = None
    definitions = {
        "settings.gradle.kts": b'rootProject.name = "fixture"\n',
        "version.properties": b"versionName=1.0.0\nversionCode=1\n",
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
            "shared/card/routes.mjs": (b"// CARD route verifier\n", 0o644),
            "shared/card/routes.md": (b"# Generated CARD routes\n", 0o644),
            "shared/card/renderer.md": (b"# Standalone renderer\n", 0o644),
            "shared/card/process-states.md": (b"# CARD recovery state contracts\n", 0o644),
            "shared/card/export-commit.md": (b"# CARD atomic public commit\n", 0o644),
            "shared/card/component-operations.md": (b"# CARD registered component operations\n", 0o644),
            "docs/shared/card/copy-selection.md": (b"# CARD source-bound copy\n", 0o644),
            "docs/overview/mermaid.min.js": (b"/* offline diagram renderer */", 0o644),
            "docs/plugin/standard/chat/chat-stream-recovery.md": (b"# Chat stream recovery state contract\n", 0o644),
            "docs/plugin/standard/chat/attachments.md": (b"# AF01-AF08 original attachment state contract\n", 0o644),
            ".gitattributes": (b"plugin/standard/cards/ui/card-write-contract.js text eol=lf\n", 0o644),
            "services/account/deploy/publish-proxy.py": (b"# Release metadata route helper\n", 0o644),
            "dev/release/public_projection.py": (b"# Approved public projection\n", 0o644),
            "dev/release/publish-routes.py": (b"# Reviewed exact route deployment\n", 0o644),
            "dev/deploy/proxy_config.py": (b"# Neutral proxy transaction\n", 0o644),
            "docs/dev/release-downloads.md": (b"# Publication state machine\n", 0o644),
            "docs/dev/release-boundary.md": (b"# Exact route state machine\n", 0o644),
            "docs/device/android/ssh-transport.md": (b"# SSH transport states\n", 0o644),
            "docs/device/android/computer-connection.md": (b"# Computer readiness states\n", 0o644),
            "dev/checks/device/android/ssh-transport.mjs": (b"// SSH trace adapter\n", 0o644),
            "dev/checks/device/android/computer-connection-contract.mjs": (b"// Readiness trace adapter\n", 0o644),
            "device/windows/public-sync/README.md": (b"# Relay owner lifecycle\n", 0o644),
            "dev/checks/device/windows/relay-lifecycle.mjs": (b"// Relay trace verifier\n", 0o644),
            f"{android}/src/main/Added.kt": (b"new device source\r\n", 0o644),
            "scripts/build-android.sh": (b"#!/bin/sh\r\nexit 0\r\n", 0o755),
            "dev/release/verify-extra.py": (b"#!/usr/bin/env python3\r\n", 0o755),
            "dev/release/windows-runtime-requirements.txt": (b"fixture-runtime==1\r\n", 0o644),
            "dev/checks/device/windows/windows-contracts.ps1": (b"exit 0\r\n", 0o644),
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
            "docs/shared/web/chat-composer.md": (b"# Chat composer contract\n", 0o644),
            "docs/device/windows/pen-annotation.md": (b"# Pen annotation contract\n", 0o644),
            "docs/plugin/harness/harness-loop-contract.md": (b"# Assistant tool rounds\n", 0o644),
            "docs/plugin/harness/model-harness-protocol.md": (b"# Model permission contract\n", 0o644),
            "docs/plugin/model/model-harness-boundary.md": (b"# Model and harness boundary\n", 0o644),
            "docs/plugin/standard/settings/model-resolution.md": (b"# Model settings resolution\n", 0o644),
            "docs/shared/personal/card-management.md": (b"# Native card save contract\n", 0o644),
            "docs/shared/personal/card-lookup.md": (b"# Card lookup contract\n", 0o644),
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
        (self.repo / "version.properties").unlink()
        production = {
            "settings.gradle.kts": self.definitions["settings.gradle.kts"],
            "dev/release/version.properties": self.definitions["version.properties"],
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
            "dev/build/superagent-client/.gitattributes": b"* text eol=lf\n",
            "plugin/harness/superagent/panel/ui/.gitattributes": b"upstream/** -text\n",
            "plugin/harness/superagent/panel/ui/upstream/LICENSE": b"synthetic license\n",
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
        self.write("dev/release/version.properties", self.definitions["version.properties"])
        self.write(".gitignore", b"/dev/release/version.properties\n")
        with self.assertRaisesRegex(ValueError, "Incomplete Reduction sources"):
            inventory(self.repo)

    def test_docs_site_owner_sources_survive_archive_and_gitless_layout_check(self):
        if shutil.which("node") is None:
            self.skipTest("The production layout checker requires Node.js")
        current = Path(__file__).resolve().parents[2]
        production = {
            "dev/docs-site/package.json": b'{"private":true,"type":"module"}',
            "dev/docs-site/package-lock.json": b'{"lockfileVersion":3}',
            "dev/docs-site/docusaurus.config.mjs": b'export default {title: "fixture"};\n',
            "dev/docs-site/prepare.mjs": b'export const fixture = true;\n',
            "dev/docs-site/localization.mjs": b'export const locales = ["zh","en"];\n',
            "dev/docs-site/theme.css": b':root { color: black; }\n',
            "dev/docs-site/translations.json": b'{"translations":[]}',
            "dev/docs-site/src/theme/MDXComponents/A/index.jsx": b'export default function A() { return null; }\n',
            "dev/checks/dev/docs-site/docs-site-contract.mjs": b'// Checks belong to the actual docs-site source module.\n',
        }
        for name, data in production.items():
            self.write(name, data)
        for name in ("dev/checks/support/check-layout.mjs", "dev/checks/support/repository.cjs"):
            self.write(name, (current / name).read_bytes())
        excluded = (
            "dev/docs-site/build/index.html",
            "dev/docs-site/node_modules/vendor/index.js",
            "dev/docs-site/.docusaurus/generated.json",
            "dev/docs-site/.cache/compiled.js",
            "dev/docs-site/secrets/password.txt",
            "dev/docs-site/auth.json",
            "dev/docs-site/local.env",
            "dev/docs-site/client.key",
            "dev/docs-site/output.log",
        )
        for name in excluded:
            self.write(name, b'fixture excluded data')
        self.commit()  # Even force-indexed generated files and credentials remain excluded.
        records = inventory(self.repo)
        archive = self.root / "docs-owner-source.tar"
        write_source_archive(self.repo, archive, records)
        restored = self.root / "without-git"
        unpack_source(archive, restored, hashlib.sha256(archive.read_bytes()).hexdigest())
        self.assertFalse((restored / ".git").exists())
        for name, data in production.items():
            self.assertEqual((restored / name).read_bytes(), data)
        for name in excluded:
            self.assertNotIn(name, records)
            self.assertFalse((restored / name).exists())
        checker = restored / "dev/checks/support/check-layout.mjs"
        result = subprocess.run(["node", str(checker)], cwd=self.root, text=True, capture_output=True)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("PASS test layout", result.stdout)
        # The real gate must still reject a missing owner; no placeholder or weakened rule hides it.
        shutil.rmtree(restored / "dev/docs-site")
        missing = subprocess.run(["node", str(checker)], cwd=self.root, text=True, capture_output=True)
        self.assertNotEqual(missing.returncode, 0)
        self.assertIn("no matching repository module dev/docs-site", missing.stderr)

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


if __name__ == "__main__":
    unittest.main()
