"""Synthetic v2 diagnostic journals for the disposable Android startup benchmark."""
import hashlib
import io
import json
import sys
import tarfile
from pathlib import Path
from uuid import UUID


def encoded(value):
    # Android org.json quotes all slashes when computing the canonical record digest.
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).replace("/", "\\/").encode()


def digest(data):
    return hashlib.sha256(data).hexdigest()


def identity(number):
    return str(UUID(int=number))


def fixtures(directory):
    device, owner = identity(10), identity(20)
    payload = encoded({"result": "ok"})
    body_hash = digest(payload)
    for kind in ("history", "interrupted"):
        files = {}
        def add(name, content):
            name = "diagnostics/v2/" + name
            info = tarfile.TarInfo(name)
            info.size = len(content)
            info.mode = 0o600
            archive.addfile(info, io.BytesIO(content))
            files[name] = digest(content)

        with tarfile.open(directory / (kind + ".tar"), "w") as archive:
            add("manifest.json", encoded({"schemaVersion": 2, "deviceId": device, "retention": "retain_all"}))
            add("evidence/" + body_hash[:2] + "/" + body_hash, payload)
            if kind == "interrupted":
                add("recorders/" + owner + ".json", encoded({"schemaVersion": 2, "processInstanceId": owner}))
                add("recorders/" + owner + ".lock", b"")
            for i in range(78):
                trace = identity(1000 + i)
                last = None
                for j in range(5):
                    process = owner if kind == "interrupted" and (i, j) == (0, 4) else identity(21)
                    segment = f"{j+1:016}-{process}"
                    rows = []
                    for k in range(4):
                        facts = dict(schemaVersion=2, contractVersion=2, eventType="trace.finished",
                                     traceId=trace, spanId=trace, parentSpanId=None, links=[], component="benchmark",
                                     businessRefs={}, outcome="ok", dataRef=dict(schemaVersion=2, sha256=body_hash,
                                         bytes=len(payload), mimeType="application/json", name="event-data",
                                         redacted=True, complete=True, completeness="redacted"))
                        if kind == "interrupted" and i == 0:  # This trace has no terminal event.
                            facts.update(eventType="trace.started", outcome="")
                        row = dict(**facts, fingerprint=digest(encoded(facts)), deviceId=device, sequence=1+i*20+j*4+k,
                                   eventId=identity(10000+i*20+j*4+k), processInstanceId=process, originProcessInstanceId=process,
                                   monotonicOffsetNs=i*20+j*4+k, build="benchmark", contractIssues=[],
                                   atUtc="2026-01-01T00:00:00Z", observedAtUtc="2026-01-01T00:00:00Z",
                                   segmentId=segment, previousSegmentId=last, completeness="complete")
                        row["recordDigest"] = digest(encoded(row))
                        rows.append(encoded(row) + b"\n")
                    if kind == "interrupted" and (i, j) == (1, 4):
                        rows.append(b'{"partial":')
                    add("traces/" + trace + "/" + segment + ".jsonl", b"".join(rows))
                    last = segment
        (directory / (kind + ".hashes.json")).write_text(json.dumps(files))


def verify(archive_stream, directory, kind):
    expected = json.loads((directory / (kind + ".hashes.json")).read_text())
    found, reasons, blobs, incomplete = set(), [], {}, []
    with tarfile.open(fileobj=archive_stream, mode="r|*") as archive:
        for member in archive:
            if not member.isfile():
                continue
            name = member.name.removeprefix("files/")
            data = archive.extractfile(member).read()
            if name in expected:
                if expected[name] != digest(data):
                    raise ValueError("Historical bytes changed: " + name)
                found.add(name)
            elif name.endswith(".jsonl"):
                for line in data.splitlines():
                    row = json.loads(line)
                    if row["eventType"] == "recovery.observed":
                        reasons.append(row["dataRef"]["sha256"])
            if "/evidence/" in name:
                blobs[digest(data)] = data
            if name.endswith("/health.json"):
                incomplete = json.loads(data)["incompleteTraces"]
    observed = sorted(json.loads(blobs[key])["reason"] for key in reasons)
    wanted = ["recorder_interrupted", "segment_damaged"] if kind == "interrupted" else []
    if set(expected) != found or observed != wanted or set(incomplete) != ({identity(1001)} if wanted else set()):
        raise ValueError(f"Recovery mismatch: {len(found)}/{len(expected)} originals, {observed}, incomplete={incomplete}")
    return dict(originals=len(found), recoveryReasons=observed)


if __name__ == "__main__":
    if sys.argv[1] == "seed":
        fixtures(Path(sys.argv[2]))
    elif sys.argv[1] == "verify":
        with open(sys.argv[4], "rb") as archive:
            print(json.dumps(verify(archive, Path(sys.argv[2]), sys.argv[3])))
    else:
        raise ValueError("Expected seed or verify")

