import copy
import hashlib
import importlib.util
from pathlib import Path
import sqlite3
import tempfile
import unittest

spec = importlib.util.spec_from_file_location("convert_chief", Path(__file__).with_name("convert-chief-ledger.py"))
converter = importlib.util.module_from_spec(spec)
spec.loader.exec_module(converter)


class PaperConversionTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.artifacts = Path(self.temp.name)
        self.bytes = b"%PDF-1.7 fixture original"
        (self.artifacts / "original.pdf").write_bytes(self.bytes)
        self.digest = hashlib.sha256(self.bytes).hexdigest()
        self.receipt = {"arxivId": "1706.03762v7", "pdfSha256": self.digest, "card": "saved card"}

    def test_scalar_evidence_moves_once_and_keeps_original_bytes_and_input_identity(self):
        ticket = dict(self.receipt, requestedArxivId="1706.03762", papers=[
            {"arxivId": "2310.06825v1", "pdfSha256": "a" * 64}])
        self.assertTrue(converter.normalize_papers(ticket, self.artifacts))
        self.assertNotIn("pdfSha256", ticket)
        self.assertNotIn("card", ticket)
        self.assertEqual("1706.03762v7", ticket["arxivId"])
        self.assertEqual("1706.03762", ticket["requestedArxivId"])
        self.assertEqual(self.receipt, ticket["papers"][0])
        self.assertEqual(2, len(ticket["papers"]))
        self.assertFalse(converter.normalize_papers(ticket, self.artifacts))
        self.assertEqual(self.bytes, (self.artifacts / "original.pdf").read_bytes())

    def test_matching_duplicate_is_collapsed_without_losing_personal_card_identity(self):
        row = dict(self.receipt, personalCardId="stable-id")
        ticket = dict(self.receipt, papers=[row])
        self.assertTrue(converter.normalize_papers(ticket, self.artifacts))
        self.assertEqual([row], ticket["papers"])

    def test_conflicts_and_missing_originals_refuse_without_modifying_receipts(self):
        for change in ({"pdfSha256": "b" * 64}, {"card": "different card"}):
            ticket = dict(self.receipt, papers=[dict(self.receipt, **change)])
            before = copy.deepcopy(ticket)
            with self.assertRaises(ValueError):
                converter.normalize_papers(ticket, self.artifacts)
            self.assertEqual(before, ticket)
        (self.artifacts / "original.pdf").unlink()
        ticket = dict(self.receipt)
        with self.assertRaises(ValueError):
            converter.normalize_papers(ticket, self.artifacts)
        self.assertEqual(self.receipt, ticket)

    def test_unpinned_or_invalid_array_is_not_silently_accepted(self):
        for ticket in ({"arxivId": "1706.03762", "pdfSha256": self.digest},
                       {"papers": "not an array"}, {"papers": [self.receipt, self.receipt]}):
            before = copy.deepcopy(ticket)
            with self.assertRaises(ValueError):
                converter.normalize_papers(ticket, self.artifacts)
            self.assertEqual(before, ticket)


class HistoricalQuestionsAndDeliveriesTest(unittest.TestCase):
    def test_conversion_respects_question_provenance_and_keeps_named_card_constraint(self):
        text = "连接仍然中断，要稍后再试一次吗？"
        retry = {"status": "paused", "failureKind": "network_retries_exhausted", "userQuestion": text}
        item = {"kind": "card", "id": "slot", "subject": "folder/card", "namedCard": True}
        ticket = dict(retry, userQuestion="请提供哪份样本获准公开的确认。", nodes=[{"deliverables": [item]}])
        self.assertTrue(converter.normalize_ticket_questions_and_plans(ticket))
        self.assertEqual("chief", ticket["questionSource"])
        self.assertEqual("请提供哪份样本获准公开的确认。", ticket["userQuestion"])
        self.assertEqual({"kind": "card", "id": "slot", "subject": "folder/card", "plannedCard": True}, item)
        self.assertFalse(converter.normalize_ticket_questions_and_plans(ticket))
        self.assertTrue(converter.normalize_ticket_questions_and_plans(retry))
        self.assertNotIn("userQuestion", retry)
        typed = dict(retry, userQuestion=text, questionSource="chief")
        self.assertFalse(converter.normalize_ticket_questions_and_plans(typed))
        self.assertEqual(text, typed["userQuestion"])

    def test_only_selected_work_order_answers_are_archived_without_replaying_or_rekeying(self):
        old, new = "a" * 64, "b" * 64
        receipt = '["project","order","input","reply"]'
        with tempfile.TemporaryDirectory() as folder:
            source, target = Path(folder) / "source.sqlite3", Path(folder) / "converted.sqlite3"
            db = sqlite3.connect(source)
            with db:
                db.executescript("""
                    CREATE TABLE user_answer(version TEXT PRIMARY KEY, answer TEXT NOT NULL, shown_question TEXT, source_question TEXT);
                    CREATE TABLE answer_delivery(version TEXT PRIMARY KEY, pending TEXT NOT NULL);
                    CREATE TABLE delivery_order(id TEXT PRIMARY KEY, project TEXT NOT NULL);
                    CREATE TABLE question_archive(version TEXT PRIMARY KEY, project TEXT NOT NULL, item TEXT NOT NULL,
                        source TEXT NOT NULL, prompt TEXT NOT NULL, at INTEGER NOT NULL);
                    INSERT INTO delivery_order VALUES ('order', 'project');
                """)
                db.executemany("INSERT INTO user_answer VALUES(?,?,?,?)", [(old, receipt, "displayed", "original"), (new, receipt, "current", "current")])
                db.execute("INSERT INTO answer_delivery VALUES(?,?)", (old, "queued reply"))
            db.close()
            source_bytes = source.read_bytes()
            with self.assertRaises(ValueError):
                converter.archive_answer_sources(source, target, ["c" * 64])
            self.assertFalse(target.exists())
            converter.archive_answer_sources(source, target, [old, old])
            db = sqlite3.connect(target)
            with db:
                self.assertEqual([("project", "order", old, "displayed")],
                                 db.execute("SELECT project,item,source,prompt FROM question_archive").fetchall())
                self.assertEqual([(old, receipt), (new, receipt)], db.execute("SELECT version,answer FROM user_answer ORDER BY version").fetchall())
                self.assertEqual([(old, "queued reply")], db.execute("SELECT version,pending FROM answer_delivery").fetchall())
            db.close()
            self.assertEqual(source_bytes, source.read_bytes())


if __name__ == "__main__":
    unittest.main()
