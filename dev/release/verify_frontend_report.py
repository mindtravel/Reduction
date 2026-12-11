"""Verify a browser journey report and its screenshots against the tested desktop JAR."""
import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import struct
import zlib

from android_transport import require, sha
from installed_http_check import ASSETS as HTTP_ASSETS, MANIFEST_NAME, manifest_digest


def evidence_file(root, name):
    require(isinstance(name, str) and bool(name), "Missing frontend evidence file name")
    relative = PurePosixPath(name)
    require(not relative.is_absolute() and str(relative) == name and ".." not in relative.parts
            and not any(c in name for c in "\\:\r\n\0"), f"Invalid frontend evidence path: {name!r}")
    path = root / relative
    require(path.is_file() and path.resolve() == path, f"Missing or linked frontend evidence file: {name}")
    return path


def verify_png(path):
    error = f"Invalid PNG screenshot: {path.name}"
    data = memoryview(path.read_bytes())
    require(path.suffix.lower() == ".png" and data[:8] == b"\x89PNG\r\n\x1a\n", error)
    offset, image_bytes = 8, 0
    while offset + 12 <= len(data):
        size, kind = struct.unpack_from(">I4s", data, offset)
        end = offset + 8 + size
        require(end + 4 <= len(data) and zlib.crc32(data[offset + 4:end]) == struct.unpack_from(">I", data, end)[0],
                error)
        if offset == 8 or kind == b"IHDR":
            require(offset == 8 and kind == b"IHDR" and size == 13, error)
            width, height, depth, color, compression, filtering, interlace = struct.unpack_from(">IIBBBBB", data, offset + 8)
            depths = {0: (1, 2, 4, 8, 16), 2: (8, 16), 3: (1, 2, 4, 8), 4: (8, 16), 6: (8, 16)}
            require(width and height and depth in depths.get(color, ()) and compression == filtering == 0
                    and interlace in (0, 1), error)
        elif kind == b"IDAT":
            image_bytes += size
        elif kind == b"IEND":
            require(size == 0 and image_bytes > 0 and end + 4 == len(data), error)
            return
        offset = end + 4
    raise ValueError(error)


def verify_chat(scenario, name):
    chat = scenario.get("chat")
    require(isinstance(chat, dict), f"Missing chat evidence: {name}")
    for key in ("modelRequests", "bridgeSubmissions"):
        require(type(chat.get(key)) is int and chat[key] == 1, f"Expected one {key}: {name}")
    messages = chat.get("historyBeforeReload")
    require(isinstance(messages, list) and len(messages) == 2, f"Expected two stored chat messages: {name}")
    ids = set()
    for message, role, field in zip(messages, ("user", "assistant"), ("prompt", "reply")):
        require(isinstance(message, dict) and message.get("role") == role
                and isinstance(chat.get(field), str) and chat[field].strip()
                and message.get("content") == chat[field], f"Chat {role} differs from its fixture: {name}")
        message_id = message.get("id")
        require(isinstance(message_id, str) and message_id.strip() and message_id not in ids,
                f"Invalid chat message identity: {name}")
        ids.add(message_id)
    require(chat.get("historyAfterReload") == messages and chat.get("visibleAfterReload") == messages,
            f"Reloaded chat differs from stored messages: {name}")
    images = scenario["screenshots"]
    require(f"{name}-chat.png" in images and f"{name}-restored.png" in images,
            f"Missing chat or restored card screenshot: {name}")


def verify_http_scenario(root, scenario, name, jar_sha, report):
    """Check the browserless installed-package evidence and its checkout manifest."""
    require(name == "installed-http", f"Unexpected browserless scenario: {name}")
    assets = scenario.get("assets")
    require(isinstance(assets, dict) and set(assets) == set(HTTP_ASSETS),
            f"Missing browserless UI assets: {name}")
    require(all(isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value)
                for value in assets.values()), f"Invalid browserless asset digest: {name}")
    manifest = json.loads(evidence_file(root, MANIFEST_NAME).read_text(encoding="utf-8"))
    require(manifest.get("assets") == assets, f"Browserless assets differ from their manifest: {name}")
    require(manifest.get("desktopJarSha256") == jar_sha, f"Browserless manifest names another desktop JAR: {name}")
    digest = manifest_digest(assets)
    require(report.get("assetManifestSha256") == digest
            and scenario.get("assetManifestSha256", digest) == digest,
            f"Browserless asset manifest digest differs: {name}")
    card = scenario.get("card")
    require(isinstance(card, dict), f"Missing browserless card evidence: {name}")
    require(isinstance(card.get("cardId"), str) and card["cardId"].strip()
            and card.get("createdStatus") == "created" and card.get("savedStatus") == "saved"
            and isinstance(card.get("path"), str) and card["path"].strip()
            and card.get("resolvedId") == card["cardId"] and card.get("listed") is True,
            f"Browserless card write and read-back differ: {name}")
    seeded, edited = card.get("seededText"), card.get("editedText")
    require(isinstance(seeded, str) and seeded.strip() and isinstance(edited, str) and edited.strip()
            and edited != seeded, f"Missing browserless card text: {name}")
    require(all(isinstance(card.get(key), str) and re.fullmatch(r"[0-9a-f]{64}", card[key])
                for key in ("documentSha256", "editedDocumentSha256"))
            and card["documentSha256"] != card["editedDocumentSha256"],
            f"Invalid browserless card digest: {name}")
    history = scenario.get("history")
    require(isinstance(history, dict), f"Missing browserless history: {name}")
    rows = {}
    for key in ("before", "after", "reload"):
        value = history.get(key)
        require(isinstance(value, list) and all(
            isinstance(row, dict) and isinstance(row.get("id"), str) and row["id"].strip()
            and row.get("role") in ("user", "assistant") and isinstance(row.get("content"), str)
            for row in value), f"Invalid browserless history: {name}")
        require(len({row["id"] for row in value}) == len(value), f"Duplicate browserless message ID: {name}")
        rows[key] = value
    require(rows["after"] == rows["before"] == rows["reload"], f"Reloaded history differs: {name}")
    require(history.get("ids") == [row["id"] for row in rows["before"]],
            f"Browserless history IDs differ: {name}")
    reload = scenario.get("reload")
    require(isinstance(reload, dict) and reload.get("indexSha256") == assets["index.html"]
            and reload.get("historySame") is True, f"Browserless reload evidence differs: {name}")
    host, shutdown = scenario.get("host"), scenario.get("shutdown")
    require(isinstance(host, dict) and type(host.get("pid")) is int and host["pid"] > 0
            and host.get("ready") is True and isinstance(shutdown, dict)
            and shutdown.get("state") == "gone" and shutdown.get("pid") == host["pid"],
            f"Browserless host was not stopped: {name}")


def verify(evidence, jar_sha, *, require_chat=False, require_schema=None):
    root = evidence.resolve(strict=True)
    raw = evidence_file(root, "report.json").read_bytes()
    report = json.loads(raw)
    require(isinstance(report, dict) and type(report.get("schema")) is int and report["schema"] in (1, 2, 3)
            and report.get("status") == "passed" and report.get("negativeControl", True) is None,
            "Expected a passing frontend report with negativeControl set to null")
    require(require_schema is None or report["schema"] == require_schema,
            f"Expected a schema {require_schema} frontend report")
    require(not require_chat or report["schema"] == 2, "Expected a schema 2 frontend report with chat evidence")
    require(isinstance(jar_sha, str) and re.fullmatch(r"[0-9a-f]{64}", jar_sha)
            and report.get("desktopJarSha256") == jar_sha, "Frontend report differs from the frozen desktop JAR")
    scenarios = report.get("scenarios")
    require(isinstance(scenarios, list), "Missing frontend scenarios")
    ids, screenshots = set(), set()
    for scenario in scenarios:
        require(isinstance(scenario, dict), "Invalid frontend scenario")
        name = scenario.get("id")
        require(isinstance(name, str) and name.strip() and name not in ids, "Missing or duplicate frontend scenario ID")
        ids.add(name)
        require(scenario.get("status") == "passed" and scenario.get("errors", []) == []
                and scenario.get("rejectedMoves", 0) == 0, f"Frontend scenario did not pass: {name}")
        steps = scenario.get("steps")
        require(isinstance(steps, list) and steps and all(
            isinstance(step, dict) and step.get("status") == "passed" and isinstance(step.get("label"), str)
            and step["label"].strip() for step in steps), f"Missing or incomplete frontend steps: {name}")
        if report["schema"] == 3:
            verify_http_scenario(root, scenario, name, jar_sha, report)
            continue
        card = scenario.get("card")
        require(isinstance(card, dict) and isinstance(card.get("cardId"), str) and card["cardId"].strip()
                and isinstance(card.get("documentSha256"), str) and re.fullmatch(r"[0-9a-f]{64}", card["documentSha256"]),
                f"Missing card identity or document digest: {name}")
        visible = card.get("visibleText")
        require(isinstance(card.get("seededText"), str) and card["seededText"].strip() and isinstance(visible, dict)
                and visible.get("text") == card["seededText"] and visible.get("topHit") == "IFRAME",
                f"Missing visible card text for the seeded content: {name}")
        images = scenario.get("screenshots")
        require(isinstance(images, list) and images, f"Missing frontend screenshot: {name}")
        if report["schema"] == 2:
            verify_chat(scenario, name)
        for image in images:
            path = evidence_file(root, image)
            require(path not in screenshots, f"Reused frontend screenshot: {image}")
            verify_png(path)
            screenshots.add(path)
    if report["schema"] == 3:
        require(ids == {"installed-http"}, "Missing browserless installed-package scenario")
    else:
        require({"desktop-mouse", "narrow-touch"} <= ids, "Missing desktop-mouse or narrow-touch frontend scenario")
    return hashlib.sha256(raw).hexdigest()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--evidence", required=True, type=Path)
    parser.add_argument("--jar", required=True, type=Path)
    parser.add_argument("--require-chat", action="store_true", help="Require the current chat and card journey schema")
    parser.add_argument("--require-schema", type=int, help="Require one report schema generation")
    args = parser.parse_args()
    try:
        print(verify(args.evidence, sha(args.jar), require_chat=args.require_chat,
                     require_schema=args.require_schema))
    except (ValueError, OSError) as error:
        parser.exit(1, f"{error}\n")
