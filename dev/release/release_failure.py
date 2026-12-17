"""Turn a failed release log into the task name and the first assertion or error."""
import argparse
import json
from pathlib import Path
import re

MAX_MESSAGE = 500
NOISE = re.compile(r"^(?:FAILURE: Build failed with an exception\.?|"
                   r"\* Try:|\* What went wrong:|\* Exception is:)$")
TASK_PATTERNS = (
    re.compile(r"Execution failed for task '([^']+)'"),
    re.compile(r"^>\s*Task\s+(\S+)\s+FAILED\b"),
    re.compile(r"^FAILED\s+(?:NOT RUN\s+)?(\S+?):\s*(.*)$"),
    re.compile(r"^FAILED\s+([A-Z][A-Z0-9_]*)\b"),
    re.compile(r"^\s*([\w.$]+(?:\s*>\s*[^\s]+)+)\s+FAILED\b"),
    re.compile(r"^\s*✖\s+(.+?)(?:\s+\([^)]*\))?\s*$"),
    re.compile(r"^\s*(?:FAIL|ERROR):\s+(\S+)"),
)
ASSERTION = re.compile(
    r"(?:AssertionError|Assertion failed|ERR_ASSERTION|java\.lang\.\w*Error|"
    r"java\.lang\.\w*Exception|\bException\b:|\bError\s*:|expected:|Expected\s|actual:|"
    r"not ok\b)")
FAILED_DETAIL = re.compile(r"^FAILED\s+(?:NOT RUN\s+)?(\S+?):\s*(.+)$")


def _read(path):
    try:
        return Path(path).read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError:
        return []


def _task_from_line(line):
    for pattern in TASK_PATTERNS:
        match = pattern.search(line)
        if match:
            task = match.group(1).strip()
            detail = match.group(2).strip() if match.lastindex and match.lastindex >= 2 else ""
            return task, detail
    return None, ""


def _summary_record(summary):
    if summary is None:
        return None
    if isinstance(summary, (str, Path)):
        try:
            summary = json.loads(Path(summary).read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return None
    if not isinstance(summary, dict):
        return None
    failed = summary.get("failed")
    if isinstance(failed, list):
        for row in failed:
            if isinstance(row, dict) and row.get("task"):
                return str(row["task"]), str(row.get("message", "")).strip()
    return None


def _failure_record(failures):
    if not failures:
        return None
    for row in failures:
        if not isinstance(row, dict):
            continue
        task = row.get("check") or row.get("task")
        message = row.get("detail") or row.get("message")
        if task or message:
            return (str(task).strip() if task else None, str(message or "").strip())
    return None


def _message_from_lines(lines):
    # A Gradle "What went wrong" section puts the actual reason on the line after the task name.
    for index, line in enumerate(lines):
        if line.strip() == "* What went wrong:":
            for following in lines[index + 1:]:
                text = following.strip()
                if not text:
                    break
                if text.startswith("Execution failed for task"):
                    continue
                return text.lstrip("> ").strip()
    for line in lines:
        text = line.strip()
        if not text or NOISE.match(text):
            continue
        task, detail = _task_from_line(line)
        if detail:
            return detail
        if task and not ASSERTION.search(text):
            continue
        if text.startswith("> ") and not text.startswith("> Task "):
            return text[2:].strip()
        if ASSERTION.search(text):
            return text.lstrip("> ").strip()
    for line in reversed(lines):
        text = line.strip()
        if text and not NOISE.match(text):
            return text.lstrip("> ").strip()
    return ""


def describe(log_path, *, summary=None, failures=None, task=None, error=None):
    """Return the failed task, the first assertion or error text, and the log path."""
    lines = _read(log_path)
    found_task = found_message = None
    record = _summary_record(summary) or _failure_record(failures)
    if record is not None:
        found_task, found_message = record
    if found_task is None:
        for line in lines:
            name, detail = _task_from_line(line)
            if name:
                found_task = name
                if detail and found_message is None:
                    found_message = detail
                break
    if not found_message:
        found_message = _message_from_lines(lines)
    if not found_message and error:
        found_message = str(error)
    if not found_task:
        found_task = task
    return {"task": found_task, "message": (found_message or "no error text found")[:MAX_MESSAGE],
            "log": str(log_path)}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--log", required=True, type=Path)
    parser.add_argument("--summary", type=Path)
    parser.add_argument("--task")
    parser.add_argument("--error")
    parser.add_argument("--format", action="store_true",
                        help="print 'task: message; log: path' instead of JSON")
    args = parser.parse_args(argv)
    record = describe(args.log, summary=args.summary, task=args.task, error=args.error)
    if args.format:
        print(f"{record['task'] or 'unknown task'}: {record['message']}; log: {record['log']}")
    else:
        print(json.dumps(record, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
