"""Join complete Windows checks only when they exercised the same sealed package."""
import argparse
import json
import os
from pathlib import Path
from zipfile import ZipFile

from android_transport import sha

CHECKS_FILE = Path(__file__).resolve().parents[2] / "dev/checks/platform/windows/checks.json"
SUITES = ("Package", "Interactive")


def load_check_definitions(path=CHECKS_FILE):
    """Read the one Windows acceptance list shared with the PowerShell runner."""
    definitions = json.loads(Path(path).read_text(encoding="utf-8"))
    ids = set()
    for definition in definitions:
        check_id, suite = definition.get("id"), definition.get("suite")
        if not isinstance(check_id, str) or not check_id or check_id in ids:
            raise ValueError("Invalid or duplicate Windows check id: " + str(check_id))
        if suite not in SUITES:
            raise ValueError("Unknown Windows check suite: " + str(suite))
        ids.add(check_id)
    return definitions


def _required_checks(definitions):
    required = {suite: set() for suite in SUITES}
    for definition in definitions:
        required[definition["suite"]].add(definition["id"])
    return required


REQUIRED = _required_checks(load_check_definitions())
# Only the already-published legacy Android recovery entry consumes this schema.
# Its original receipt is immutable and must not inherit new candidate gates.
LEGACY_WINDOWS_CHECKS = frozenset({"BUILD01", "INSTALL01", "LIBRARY01", "GESTURE01",
                                  "CAPTURE01", "CARD01", "SHELL01", "REPLY01"})


def verify(receipts):
    if len(receipts) != len(REQUIRED) or {r.get("suite") for r in receipts} != set(REQUIRED):
        raise ValueError("Every Windows contract suite must complete")
    for receipt in receipts:
        if receipt.get("schema") != 1 or not REQUIRED[receipt["suite"]].issubset(receipt.get("checks", [])):
            raise ValueError("Incomplete Windows contract evidence")
    fields = ("packageSha256", "manifestSha256", "sourceVersion", "releaseId")
    for field in fields:
        if not receipts[0].get(field) or any(r.get(field) != receipts[0][field] for r in receipts):
            raise ValueError(f"Windows candidates differ at {field}")
    return {"schema": 1, **{field: receipts[0][field] for field in fields},
            "checks": sorted(set().union(*REQUIRED.values())), "runId": os.environ.get("GITHUB_RUN_ID"),
            "commit": os.environ.get("GITHUB_SHA"), "repository": os.environ.get("GITHUB_REPOSITORY")}


def verify_windows_seal(apk, receipt, expected_digest):
    if not expected_digest or sha(receipt) != expected_digest:
        raise ValueError("Sealed Windows verification receipt changed or is missing")
    value = json.loads(receipt.read_text())
    if value.get("schema") != 1 or value.get("mode") != "local-windows-contracts" or value.get("apkSha256") != sha(apk):
        raise ValueError("Signed APK differs from the verified candidate")
    with ZipFile(apk) as archive:
        source = archive.read("reduction-source-version.txt").decode("ascii").strip()
    if value.get("sourceVersion") != source or not LEGACY_WINDOWS_CHECKS.issubset(value.get("checks", [])):
        raise ValueError("Sealed candidate has incomplete Windows verification")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("receipts", nargs=2, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    args.output.write_text(json.dumps(verify([json.loads(p.read_text()) for p in args.receipts]), indent=2) + "\n")
