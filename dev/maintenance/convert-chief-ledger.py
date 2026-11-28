"""Offline, copy-only conversion of an older Chief ledger.

Usage: python convert-chief-ledger.py SOURCE/tickets.sqlite3 NEW/tickets.sqlite3
For verified older answer source keys, also supply --source-orders,
--target-orders and one --legacy-answer-key per answer. Install the two
verified copies together when the options are used.
The source is read-only. Move the verified output into the same workspace only
while its backend is stopped. This tool is excluded from production packages.
"""
import argparse
from contextlib import closing
import hashlib
import json
from pathlib import Path
import re
import sqlite3
import time


def normalize_papers(ticket: dict, artifacts: Path) -> bool:
    """Collapse the former scalar receipt only after checking it against preserved PDF bytes."""
    has_scalar = "pdfSha256" in ticket or ("arxivId" in ticket and "card" in ticket)
    rows = json.loads(json.dumps(ticket.get("papers", [])))
    if not isinstance(rows, list) or any(not isinstance(row, dict) for row in rows):
        raise ValueError("Invalid paper receipt array")
    identifiers = set()
    for row in rows:
        identifier, digest = row.get("arxivId"), row.get("pdfSha256")
        if (not isinstance(identifier, str) or not re.fullmatch(r"(?:[0-9]{4}\.[0-9]{4,5}|[A-Za-z.-]+/[0-9]{7})v[1-9][0-9]*", identifier)
                or not isinstance(digest, str) or not re.fullmatch(r"[0-9a-f]{64}", digest)
                or identifier in identifiers):
            raise ValueError("Invalid or duplicate versioned paper receipt")
        identifiers.add(identifier)
        if "card" in row and (not isinstance(row["card"], str) or not row["card"].strip()):
            raise ValueError("Invalid saved paper card")
    if not has_scalar:
        return False
    identifier, digest = ticket.get("arxivId"), ticket.get("pdfSha256")
    if not isinstance(identifier, str) or not re.fullmatch(r"(?:[0-9]{4}\.[0-9]{4,5}|[A-Za-z.-]+/[0-9]{7})v[1-9][0-9]*", identifier):
        raise ValueError("Historical paper has no pinned version; preserve it for manual review")
    if not isinstance(digest, str) or not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise ValueError("Historical paper has no verifiable checksum")
    original = artifacts / "original.pdf"
    if not original.is_file():
        raise ValueError("Historical paper original is missing; no evidence was discarded")
    with original.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != digest:
            raise ValueError("Historical paper original does not match its receipt")
    row = next((row for row in rows if row["arxivId"] == identifier), None)
    if row is None:
        row = {"arxivId": identifier, "pdfSha256": digest}
        rows.insert(0, row)
    elif row["pdfSha256"] != digest:
        raise ValueError("Scalar and array paper checksums conflict")
    if "card" in ticket:
        card = ticket["card"]
        if not isinstance(card, str) or not card.strip() or ("card" in row and row["card"] != card):
            raise ValueError("Scalar and array paper card receipts conflict")
        row["card"] = card
    ticket["papers"] = rows
    ticket.pop("pdfSha256", None)
    ticket.pop("card", None)
    return True


def normalize_ticket_questions_and_plans(ticket: dict) -> bool:
    changed = False
    nodes = ticket.get("nodes", [])
    question = (ticket.get("userQuestion") or "").strip()
    if question and ticket.get("questionSource") != "chief" and ticket.get("status") in {"paused", "done"}:
        if ticket["status"] == "paused" and question == former_retry_question(ticket, nodes):
            ticket.pop("userQuestion")
            ticket.pop("questionSource", None)
        else:
            ticket["questionSource"] = "chief"
        changed = True
    for node in nodes:
        for item in node.get("deliverables", []):
            if "namedCard" not in item:
                continue
            named = item.pop("namedCard")
            if not isinstance(named, bool) or item.get("kind") != "card":
                raise ValueError("Invalid historical named-card delivery")
            if named:
                item["plannedCard"] = True
            changed = True
    return changed


def former_retry_question(ticket: dict, nodes: list) -> str:
    failure = ticket.get("failureKind")
    error = ticket.get("error", "").strip()
    missing = ticket.get("deliveryProgress", {}).get("missing", [])
    unfinished = [node for node in nodes if node.get("status") != "done"]
    if failure == "permission":
        return "是否先交付本工作区的调查报告，再由 Assistant 将核准的资料交给授权工作区？"
    if failure == "network_retries_exhausted" or error.startswith("连接重试三次后仍失败"):
        return "连接仍然中断，要稍后再试一次吗？"
    if "alphaXiv" in error and ("配置" in error or "密钥" in error):
        return "要先配置 alphaXiv，还是改用已启用的公开搜索？"
    if missing:
        return f"要继续补齐「{kotlin_prefix(missing[0]['subject'])}」吗？"
    if not nodes:
        return "要让 Chief 根据原需求重新生成分工吗？"
    if not unfinished:
        return f"要根据已保存的这 {len(nodes)} 项结果继续生成摘要吗？"
    return f"要从「{kotlin_prefix(unfinished[0].get('title', ''))}」这一步继续吗？"


def kotlin_prefix(value: str) -> str:
    return value.encode("utf-16-le", "surrogatepass")[:130].decode("utf-16-le", "surrogatepass")


def archive_answer_sources(source: Path, target: Path, versions: list[str]) -> None:
    """Retire verified old source keys while keeping the original replies and pending delivery rows."""
    source = source.resolve(strict=True)
    target = target.resolve()
    if source == target or target.exists():
        raise ValueError("Choose a new work-order database; the source is never overwritten")
    with closing(sqlite3.connect(source.as_uri() + "?mode=ro", uri=True)) as original:
        columns = {row[1] for row in original.execute("PRAGMA table_info(user_answer)")}
        text_columns = [column if column in columns else "NULL" for column in ("shown_question", "source_question")]
        archives = []
        for version in dict.fromkeys(versions):
            if not re.fullmatch(r"[0-9a-f]{64}", version):
                raise ValueError("Expected a verified historical question source key")
            row = original.execute(f"SELECT answer,{','.join(text_columns)} FROM user_answer WHERE version=?",
                                   (version,)).fetchone()
            receipt = json.loads(row[0]) if row else None
            if not isinstance(receipt, list) or len(receipt) != 4 or not all(isinstance(it, str) for it in receipt):
                raise ValueError("Historical question reply is missing or invalid")
            project, order, decision, _ = receipt
            if decision != "input" or not original.execute(
                "SELECT 1 FROM delivery_order WHERE id=? AND project=?", (order, project)
            ).fetchone():
                raise ValueError("Historical reply does not belong to a linked work-order question")
            archives.append(("answered/" + version, project, order, version, row[1] or row[2] or "", time.time_ns() // 1_000_000))

        target.parent.mkdir(parents=True, exist_ok=True)
        with closing(sqlite3.connect(target)) as output:
            original.backup(output)
            with output:
                output.executemany("INSERT OR IGNORE INTO question_archive(version,project,item,source,prompt,at) VALUES(?,?,?,?,?,?)", archives)
            if output.execute("PRAGMA integrity_check").fetchone()[0] != "ok":
                raise ValueError("Converted work-order database failed integrity checking")
    print(target)


def convert(source: Path, target: Path) -> None:
    source = source.resolve(strict=True)
    target = target.resolve()
    if target.exists() or source == target:
        raise ValueError("Choose a new output database; the source is never overwritten")
    target.parent.mkdir(parents=True, exist_ok=True)
    with sqlite3.connect(source.as_uri() + "?mode=ro", uri=True) as original:
        tables = {row[0] for row in original.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        required = {"ticket", "ticket_topic", "ticket_event", "intake", "workspace_call", "workspace_card_alias",
                    "chief_report", "chief_report_page", "order_review", "order_review_answer",
                    "chief_notification_subscription", "chief_notification", "chief_notification_delivery", "chief_notification_seen"}
        if not required <= tables:
            raise ValueError("Unsupported ledger layout; preserve and inspect its evidence offline")
        if "staff_call" in tables and original.execute("SELECT 1 FROM staff_call LIMIT 1").fetchone():
            raise ValueError("Legacy Staff side-effect evidence needs explicit review; no records were discarded")
        for ticket, node, operation, fingerprint in original.execute(
            "SELECT c.ticket,c.node,c.operation,c.fingerprint FROM workspace_call c WHERE c.name='card' AND c.reserved=1 "
            "AND NOT EXISTS (SELECT 1 FROM workspace_card_alias a WHERE a.operation=c.operation)"
        ):
            encoded = json.dumps([ticket, node, "card", fingerprint], ensure_ascii=False, separators=(",", ":"))
            if operation == hashlib.sha256(encoded.encode()).hexdigest():
                raise ValueError("A historical card call lacks resource identity; review its side-effect evidence offline")
        with sqlite3.connect(target) as output:
            original.backup(output)
            with output:
                if "card_references" not in {row[1] for row in output.execute("PRAGMA table_info(chief_report)")}:
                    output.execute("ALTER TABLE chief_report ADD COLUMN card_references TEXT NOT NULL DEFAULT '[]'")
                if "card_links" not in {row[1] for row in output.execute("PRAGMA table_info(chief_notification)")}:
                    output.execute("ALTER TABLE chief_notification ADD COLUMN card_links TEXT")
                for key, project, raw in output.execute("SELECT id,project,body FROM ticket").fetchall():
                    ticket = json.loads(raw)
                    if not re.fullmatch(r"[A-Za-z0-9_-]+", key) or ticket["id"] != key or ticket["project"] != project:
                        raise ValueError("Invalid historical ticket identity")
                    artifacts = source.parent / "work" / hashlib.sha256(project.encode()).hexdigest()[:20] / key
                    changed = normalize_ticket_questions_and_plans(ticket)
                    changed = normalize_papers(ticket, artifacts) or changed
                    for name, card in ticket.get("deliveredCards", {}).items():
                        if "id" in card:
                            continue
                        revision = card.get("sha256", "")
                        identity = json.dumps(["archived-card-body", key, name, revision], ensure_ascii=False, separators=(",", ":"))
                        card["id"] = "archive-" + hashlib.sha256(identity.encode()).hexdigest()
                        card["archiveKey"] = name
                        card.setdefault("title", name)
                        body = source.parent / "work" / hashlib.sha256(project.encode()).hexdigest()[:20] / key / "cards" / revision
                        valid = bool(re.fullmatch(r"[0-9a-f]{64}", revision)) and body.is_file()
                        if valid:
                            with body.open("rb") as stream:
                                valid = hashlib.file_digest(stream, "sha256").hexdigest() == revision
                        card["archiveState"] = "verified" if valid else "unverified"
                        changed = True
                    if changed:
                        output.execute("UPDATE ticket SET body=? WHERE id=?", (json.dumps(ticket, ensure_ascii=False, separators=(",", ":")), key))
                output.execute("DROP TABLE IF EXISTS staff_call")
                output.execute("DROP TABLE IF EXISTS chief_data_upgrade")
                output.execute("PRAGMA user_version=1")
            if output.execute("PRAGMA integrity_check").fetchone()[0] != "ok":
                raise ValueError("Converted database failed integrity checking")
    print(target)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("target", type=Path)
    parser.add_argument("--source-orders", type=Path)
    parser.add_argument("--target-orders", type=Path)
    parser.add_argument("--legacy-answer-key", action="append", default=[],
                        help="verified source key of an answered historical work-order question; repeat for each key")
    args = parser.parse_args()
    order_args = (args.source_orders, args.target_orders, args.legacy_answer_key)
    if any(order_args) and not all(order_args):
        parser.error("legacy answer conversion requires --source-orders, --target-orders and --legacy-answer-key")
    if all(order_args):
        paths = (args.source, args.target, args.source_orders, args.target_orders)
        if len({path.resolve() for path in paths}) != len(paths):
            parser.error("ticket and work-order input and output paths must be distinct")
    convert(args.source, args.target)
    if all(order_args):
        archive_answer_sources(*order_args)
