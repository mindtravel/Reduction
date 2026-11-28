"""Copy and convert a stopped host's SQLite harness ledger.

Usage: python convert-dispatch-ledger.py SOURCE/harness.sqlite3 NEW/harness.sqlite3
Only terminal attempts without a dispatch phase are marked archived.
The source is read-only. The output does not replace the active ledger.
"""

import argparse
from contextlib import closing
from hashlib import sha256
from itertools import groupby
import json
import os
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory


DISPATCH_PHASES = {"reserved", "sending", "observed", "not_sent"}
TERMINAL_OUTCOMES = {"待验收", "完成", "失败", "中断", "已停止", "超时", "没有拿到内容"}


def convert_attempts(database: sqlite3.Connection) -> int:
    tables = {name for (name,) in database.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    if not {"ledger", "attempts", "payload", "evidence_wakes", "user_reviews"} <= tables:
        raise ValueError("Unsupported SQLite harness ledger tables")
    ledger = database.execute("SELECT generation,metadata FROM ledger WHERE id=1").fetchone()
    if ledger is None or ledger[0] <= 0 or json.loads(ledger[1]).get("schemaVersion") != 1:
        raise ValueError("Unsupported or uninitialized harness ledger")
    expected = dict(database.execute("SELECT number,digest FROM attempts"))
    rows = database.execute("SELECT number,part,body FROM payload ORDER BY number,part")
    converted = []
    for number, parts in groupby(rows, key=lambda row: row[0]):
        chunks = []
        for index, (_, part, body) in enumerate(parts):
            if part != index:
                raise ValueError(f"Attempt {number} has a missing payload part")
            chunks.append(body)
        raw = "".join(chunks)
        if sha256(raw.encode("utf-8")).hexdigest() != expected.pop(number, None):
            raise ValueError(f"Attempt {number} does not match its saved digest")
        attempt = json.loads(raw)
        if not isinstance(attempt, dict) or type(attempt.get("number")) is not int or attempt["number"] != number:
            raise ValueError(f"Attempt {number} has an inconsistent identity")
        phase = attempt.get("phase", "")
        if isinstance(phase, str) and phase in DISPATCH_PHASES:
            continue
        if phase not in ("", "archived"):
            raise ValueError(f"Attempt {number} has an unsupported dispatch phase")
        outcome = attempt.get("outcome")
        if not isinstance(outcome, str) or outcome not in TERMINAL_OUTCOMES:
            raise ValueError(f"Attempt {number} has no verified terminal outcome")
        if phase == "":
            attempt["phase"] = "archived"
            converted.append((number, json.dumps(attempt, ensure_ascii=False, separators=(",", ":"))))
    if expected:
        raise ValueError("Harness ledger has attempts without payloads")

    with database:
        for number, raw in converted:
            database.execute("UPDATE attempts SET digest=? WHERE number=?",
                             (sha256(raw.encode("utf-8")).hexdigest(), number))
            database.execute("DELETE FROM payload WHERE number=?", (number,))
            # Match the host's maximum part size in UTF-16 units, including astral characters.
            # At most 32768 Unicode code points always fit in 65536 UTF-16 units.
            database.executemany(
                "INSERT INTO payload(number,part,body) VALUES(?,?,?)",
                ((number, index, raw[start:start + 32768])
                 for index, start in enumerate(range(0, len(raw), 32768))),
            )
        if converted:
            database.execute("UPDATE ledger SET generation=generation+1 WHERE id=1")
    return len(converted)


def convert(source: Path, target: Path) -> int:
    source = source.resolve(strict=True)
    target = target.absolute()
    if target.exists() or target.is_symlink():
        raise ValueError("Choose a new output database")
    with TemporaryDirectory(prefix=".dispatch-ledger-", dir=target.parent) as staging:
        copy = Path(staging) / "harness.sqlite3"
        with closing(sqlite3.connect(source.as_uri() + "?mode=ro", uri=True)) as original:
            if original.execute("PRAGMA user_version").fetchone() != (1,):
                raise ValueError("Unsupported SQLite harness ledger schema")
            with closing(sqlite3.connect(copy)) as output:
                original.backup(output)
                output.execute("PRAGMA journal_mode=DELETE")
                count = convert_attempts(output)
                if output.execute("PRAGMA integrity_check").fetchall() != [("ok",)]:
                    raise ValueError("Converted harness ledger failed integrity checking")
        # Both paths are in the destination directory. A racing destination is never overwritten.
        os.link(copy, target)
    return count


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("target", type=Path)
    args = parser.parse_args()
    try:
        print(f"Archived {convert(args.source, args.target)} terminal attempts in {args.target}")
    except (OSError, ValueError, sqlite3.Error) as error:
        parser.exit(1, f"{error}\n")
