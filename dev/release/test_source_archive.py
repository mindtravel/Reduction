import json
import os
from pathlib import Path
import subprocess
import threading
from tempfile import TemporaryDirectory
import unittest

import source_archive
from source_archive import inventory, manifest_paths, source_paths, unpack_source


ROOT = Path(__file__).resolve().parents[2]


class SourceArchiveTest(unittest.TestCase):
    maxDiff = None
    definitions = {
        "settings.gradle.kts": b'rootProject.name = "fixture"\n',
        "dev/release/stages.json": b"{}\n",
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

    def test_parallel_reads_overlap_independent_files_and_keep_order(self):
        barrier = threading.Barrier(2, timeout=5)

        def read(name):
            barrier.wait()
            return name, name.encode()

        rows = source_archive._map_reads(read, ["b", "a"])
        self.assertEqual(rows, [("b", b"b"), ("a", b"a")])

    def test_parallel_reads_propagate_the_first_error(self):
        def read(name):
            if name == "b":
                raise ValueError("Input changed: b")
            return name, b""

        with self.assertRaisesRegex(ValueError, "Input changed: b"):
            source_archive._map_reads(read, ["a", "b", "c"])

    def test_source_manifest_covers_data_sources_and_unregistered_production_files(self):
        # The old hand-written include list matched `data/*/src/**`, never the real `data/src/**`,
        # so Android source was missing from the installed fingerprint. The manifest now lists
        # every production source git tracks, so a new path needs no registration.
        self.assertIn("data/src/files/RecordingFiles.kt", manifest_paths(ROOT))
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

if __name__ == "__main__":
    unittest.main()
