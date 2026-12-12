from contextlib import closing
from hashlib import sha256
import importlib.util
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest


spec = importlib.util.spec_from_file_location("dispatch_conversion", Path(__file__).with_name("convert-dispatch-ledger.py"))
conversion = importlib.util.module_from_spec(spec)
spec.loader.exec_module(conversion)


def seed(path, attempts):
    with closing(sqlite3.connect(path)) as db, db:
        db.executescript("""
            PRAGMA user_version=1;
            CREATE TABLE ledger(id INTEGER PRIMARY KEY, authority TEXT, generation INTEGER, metadata TEXT);
            INSERT INTO ledger VALUES(1, 'fixture', 11, '{"schemaVersion":1,"last":20}');
            CREATE TABLE attempts(number INTEGER PRIMARY KEY, digest TEXT);
            CREATE TABLE payload(number INTEGER,part INTEGER,body TEXT,PRIMARY KEY(number,part));
            CREATE TABLE evidence_wakes(proof INTEGER PRIMARY KEY,source INTEGER,revision INTEGER,item INTEGER,handled INTEGER);
            INSERT INTO evidence_wakes VALUES(1,2,3,4,0);
            CREATE TABLE user_reviews(id TEXT PRIMARY KEY,request TEXT,result TEXT);
            INSERT INTO user_reviews VALUES('original','request','receipt');
        """)
        for attempt in attempts:
            number = attempt["number"]
            raw = json.dumps(attempt, ensure_ascii=False)
            db.execute("INSERT INTO attempts VALUES(?,?)", (number, sha256(raw.encode()).hexdigest()))
            for part, start in enumerate(range(0, len(raw), 8192)):
                db.execute("INSERT INTO payload VALUES(?,?,?)", (number, part, raw[start:start+8192]))


class DispatchConversionTest(unittest.TestCase):
    def test_archive_keeps_evidence_and_current_rows(self):
        with TemporaryDirectory() as folder:
            source, output, repeated = [Path(folder) / name for name in ("before.sqlite3", "after.sqlite3", "repeat.sqlite3")]
            archived = {"number": 1, "outcome": "待验收", "result": "证据😀" * 20000}
            active = {"number": 2, "phase": "sending", "outcome": "", "inputSnapshot": "retained"}
            seed(source, [archived, active])
            original = source.read_bytes()
            self.assertEqual(conversion.convert(source, output), 1)
            self.assertEqual(source.read_bytes(), original)
            verified_output = output.read_bytes()
            with self.assertRaisesRegex(ValueError, "Choose a new output"):
                conversion.convert(source, output)
            self.assertEqual(output.read_bytes(), verified_output)
            self.assertEqual(conversion.convert(output, repeated), 0)
            with closing(sqlite3.connect(repeated)) as db:
                self.assertEqual(db.execute("SELECT generation,authority FROM ledger").fetchone(), (12, "fixture"))
                self.assertEqual(db.execute("SELECT result FROM user_reviews").fetchone(), ("receipt",))
                self.assertEqual(db.execute("SELECT source FROM evidence_wakes").fetchone(), (2,))
                for number, expected in [(1, {**archived, "phase": "archived"}), (2, active)]:
                    parts = [row[0] for row in db.execute(
                        "SELECT body FROM payload WHERE number=? ORDER BY part", (number,))]
                    raw = "".join(parts)
                    self.assertEqual(json.loads(raw), expected)
                    self.assertTrue(all(len(part.encode("utf-16-le")) <= 131072 for part in parts))
                    self.assertEqual(db.execute("SELECT digest FROM attempts WHERE number=?", (number,)).fetchone(),
                                     (sha256(raw.encode()).hexdigest(),))

    def test_active_legacy_row_refuses_conversion_and_preserves_source(self):
        with TemporaryDirectory() as folder:
            source, output = [Path(folder) / name for name in ("before.sqlite3", "after.sqlite3")]
            seed(source, [{"number": 1, "phase": "", "outcome": "完成"},
                          {"number": 2, "phase": "", "outcome": ""}])
            original = source.read_bytes()
            with self.assertRaisesRegex(ValueError, "Attempt 2 has no verified terminal outcome"):
                conversion.convert(source, output)
            self.assertFalse(output.exists())
            self.assertEqual(source.read_bytes(), original)


if __name__ == "__main__":
    unittest.main()
