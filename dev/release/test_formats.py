import io
import tarfile
import tempfile
import unittest
from pathlib import Path

import formats

ROOT = Path(__file__).resolve().parents[2]
STORE = ("data/src/storage/library/PersonalStore.kt", "companion object { const val CURRENT_SCHEMA_VERSION = 3 }")


def declaration(name, writes, reads, kind="UserFile<Set<String>>"):
    return f'val f = {kind}(\n    name = "{name}",\n    writes = {writes},\n    reads = 1..{reads},\n)'


class FormatsTest(unittest.TestCase):
    def test_this_source_declares_every_user_file_and_the_library(self):
        found = formats.from_tree(ROOT)
        self.assertEqual(set(found), {
            "tools.json", "workspaces.json", "integrations.json", "card-sources.json",
            "capability-packages-v1.json", "ticket-grants.json", "tool-plugins.json",
            "workspace-summaries.json", formats.LIBRARY})
        self.assertEqual(found[formats.LIBRARY], {"writes": 3, "reads": 3})

    def test_a_release_may_write_only_what_stable_reads(self):
        stable = formats.declared([STORE, ("a/src/A.kt", declaration("a.json", 1, 2))])
        ahead = formats.declared([STORE, ("a/src/A.kt", declaration("a.json", 3, 3))])
        ready = formats.declared([STORE, ("a/src/A.kt", declaration("a.json", 2, 3))])
        self.assertEqual(formats.unreadable_by(ready, stable), [])
        self.assertEqual(formats.unreadable_by(ahead, stable),
                         ["a.json: this release writes version 3, Stable reads up to 2"])

    def test_a_stable_without_declarations_reads_version_one(self):
        stable = formats.declared([STORE])
        same = formats.declared([STORE, ("a/src/A.kt", declaration("a.json", 1, 1, "EntryFile"))])
        newer = formats.declared([STORE, ("a/src/A.kt", declaration("a.json", 2, 2))])
        self.assertEqual(formats.unreadable_by(same, stable), [])
        self.assertEqual(len(formats.unreadable_by(newer, stable)), 1)

    def test_a_newer_library_schema_is_refused(self):
        stable = formats.declared([STORE])
        newer = formats.declared([(STORE[0], STORE[1].replace("= 3", "= 4"))])
        self.assertEqual(formats.unreadable_by(newer, stable),
                         ["personal library: this release writes version 4, Stable reads up to 3"])

    def test_a_declaration_the_scan_cannot_read_is_an_error(self):
        computed = 'val f = UserFile<String>(\n    name = "a.json",\n    writes = CURRENT,\n    reads = 1..CURRENT,\n)'
        with self.assertRaisesRegex(ValueError, "literals"):
            formats.declared([STORE, ("a/src/A.kt", computed)])
        with self.assertRaisesRegex(ValueError, "declared twice"):
            formats.declared([STORE, ("a/src/A.kt", declaration("a.json", 1, 1)),
                              ("b/src/B.kt", declaration("a.json", 1, 1))])
        with self.assertRaisesRegex(ValueError, "personal library"):
            formats.declared([("a/src/A.kt", declaration("a.json", 1, 1))])

    def test_tests_archived_code_and_the_definition_are_not_declarations(self):
        found = formats.declared([STORE, ("a/test/A.kt", declaration("t.json", 9, 9)),
                                  ("archive/a/src/A.kt", declaration("old.json", 9, 9)),
                                  (formats.DEFINITION, 'UserFile<JSONObject>(name = "x.json", writes = writes)')])
        self.assertEqual(set(found), {formats.LIBRARY})

    def test_a_frozen_source_archive_gives_the_same_answer_as_its_tree(self):
        with tempfile.TemporaryDirectory() as temporary:
            archive = Path(temporary) / "source.tar"
            with tarfile.open(archive, "w") as target:
                for name, text in (STORE, ("a/src/A.kt", declaration("a.json", 2, 2))):
                    data = text.encode()
                    info = tarfile.TarInfo(name)
                    info.size = len(data)
                    target.addfile(info, io.BytesIO(data))
            self.assertEqual(formats.from_archive(archive),
                             {"a.json": {"writes": 2, "reads": 2}, formats.LIBRARY: {"writes": 3, "reads": 3}})

    def archive(self, path, *sources):
        path.parent.mkdir(parents=True, exist_ok=True)
        with tarfile.open(path, "w") as target:
            for name, text in sources:
                data = text.encode()
                info = tarfile.TarInfo(name)
                info.size = len(data)
                target.addfile(info, io.BytesIO(data))
        return path

    def test_beta_is_refused_until_the_sealed_stable_can_read_what_it_writes(self):
        with tempfile.TemporaryDirectory() as temporary:
            state = Path(temporary)
            writes_two = self.archive(state / "internal/new/source.tar", STORE, ("a/src/A.kt", declaration("a.json", 2, 2)))
            self.assertEqual(formats.refused_for_beta(state, writes_two), [])  # no Stable yet
            (state / "stable").mkdir()
            (state / "stable/latest.json").write_text('{"version":"1.0.1","candidate":"old"}', encoding="utf-8")
            self.assertRegex(formats.refused_for_beta(state, writes_two)[0], "Stable 1.0.1 is missing")
            self.archive(state / "internal/old/source.tar", STORE, ("a/src/A.kt", declaration("a.json", 1, 1)))
            self.assertEqual(formats.refused_for_beta(state, writes_two),
                             ["a.json: this release writes version 2, Stable reads up to 1"])
            reads_two = self.archive(state / "internal/mid/source.tar", STORE, ("a/src/A.kt", declaration("a.json", 1, 2)))
            self.assertEqual(formats.refused_for_beta(state, reads_two), [])
            (state / "stable/latest.json").write_text('{"version":"1.0.2","candidate":"mid"}', encoding="utf-8")
            self.assertEqual(formats.refused_for_beta(state, writes_two), [])


if __name__ == "__main__":
    unittest.main()
