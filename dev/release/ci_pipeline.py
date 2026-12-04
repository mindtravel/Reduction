"""Bind CI producer artefacts and consumers to one frozen run.

The workflow compiles once in ``build-freeze`` and then restores those sealed bytes in
the Linux host/frontend, Android WebView, Android update and Windows consumers.  A
producer receipt records the run that froze the inputs; a Windows build receipt records
the single final ZIP; the final gate accepts only contract evidence that re-hashes that
same ZIP and source version.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
from zipfile import ZipFile

from android_transport import require, sha
from verify_windows_receipts import REQUIRED, verify as verify_windows_receipts

SCHEMA = 1
PRODUCER_KIND = "reduction-ci-producer"
WINDOWS_KIND = "reduction-ci-windows-build"
VERIFIED_KIND = "reduction-ci-verified"
SEALED_INPUTS = ("source.tar", "desktop.tar", "inputs.json")
APK_INPUTS = ("debug.apk", "androidTest.apk")
HASH = re.compile(r"[0-9a-f]{64}")


def read_json(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def write_json(path, value):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def _file_identity(path):
    path = Path(path)
    require(path.is_file() and not path.is_symlink(), f"Missing sealed file: {path.name}")
    return {"sha256": sha(path), "size": path.stat().st_size}


def _identity(value):
    result = {
        "runId": None if value.get("runId") in (None, "") else str(value["runId"]),
        "runAttempt": None if value.get("runAttempt") in (None, "") else int(value["runAttempt"]),
        "commit": None if value.get("commit") in (None, "") else str(value["commit"]),
        "repository": None if value.get("repository") in (None, "") else str(value["repository"]),
    }
    return result


def require_identity(receipt, expected, label="CI producer"):
    expected = _identity(expected)
    for field, value in expected.items():
        if value is not None:
            require(receipt.get(field) == value,
                    f"{label} {field} differs: expected {value!r}, got {receipt.get(field)!r}")


def apk_source_version(apk):
    with ZipFile(apk) as archive:
        names = archive.namelist()
        require(names.count("reduction-source-version.txt") == 1,
                "APK has no single compiled source identity")
        version = archive.read("reduction-source-version.txt").decode("ascii").strip()
        require(HASH.fullmatch(version) is not None, "Invalid compiled source identity in APK")
        if "reduction-source-manifest.txt" in names:
            manifest = archive.read("reduction-source-manifest.txt")
            require(hashlib.sha256(manifest).hexdigest() == version,
                    "APK source manifest digest differs from its identity")
        return version


def write_producer_receipt(inputs, debug_apk, test_apk, output, *, identity, job="build-freeze",
                           release_apk=None):
    inputs = Path(inputs).resolve()
    receipt = read_json(inputs / "inputs.json")
    require(receipt.get("schema") == SCHEMA and HASH.fullmatch(str(receipt.get("sourceVersion"))) is not None,
            "Invalid frozen CI input receipt")
    identity = _identity(identity)
    require(all(identity.values()), "Producer receipt requires run, attempt, commit and repository identity")
    artifacts = {}
    for name in ("source.tar", "desktop.tar"):
        path = inputs / name
        require(_file_identity(path)["sha256"] == receipt.get(name), f"Frozen input digest differs: {name}")
        artifacts[name] = _file_identity(path)
    artifacts["inputs.json"] = _file_identity(inputs / "inputs.json")
    for name, path in (("debug.apk", Path(debug_apk)), ("androidTest.apk", Path(test_apk))):
        artifacts[name] = _file_identity(path)
    require(apk_source_version(debug_apk) == receipt["sourceVersion"],
            "Debug APK was compiled from a different source")
    if release_apk is not None:
        artifacts["android-release.apk"] = {**_file_identity(release_apk), "signed": False}
        require(apk_source_version(release_apk) == receipt["sourceVersion"],
                "Release APK was compiled from a different source")
    value = {"schema": SCHEMA, "kind": PRODUCER_KIND, "job": job, **identity,
             "sourceVersion": receipt["sourceVersion"], "artifacts": artifacts}
    write_json(output, value)
    return value


def verify_consumer(receipt, artifacts, *, identity=None):
    """Verify downloaded bytes and the producer run before a consumer uses them."""
    receipt = read_json(receipt)
    require(receipt.get("schema") == SCHEMA and receipt.get("kind") == PRODUCER_KIND,
            "Not a CI producer receipt")
    if identity is not None:
        require_identity(receipt, identity)
    sealed = receipt.get("artifacts", {})
    for name, path in artifacts.items():
        require(name in sealed, f"Producer did not seal required input: {name}")
        actual = _file_identity(path)
        expected = sealed[name]
        require(actual["sha256"] == expected.get("sha256") and actual["size"] == expected.get("size"),
                f"Sealed input differs from the producer: {name}")
    if "inputs.json" in artifacts:
        inputs = read_json(artifacts["inputs.json"])
        require(inputs.get("schema") == SCHEMA and inputs.get("sourceVersion") == receipt.get("sourceVersion"),
                "Input receipt source version differs from the producer")
        for name in ("source.tar", "desktop.tar"):
            if name in sealed:
                require(inputs.get(name) == sealed[name]["sha256"],
                        f"Input receipt digest differs from the producer: {name}")
    if "debug.apk" in artifacts:
        require(apk_source_version(artifacts["debug.apk"]) == receipt.get("sourceVersion"),
                "Debug APK source differs from the producer")
    if "android-release.apk" in artifacts:
        require(apk_source_version(artifacts["android-release.apk"]) == receipt.get("sourceVersion"),
                "Release APK source differs from the producer")
    return receipt


def _windows_manifest(zip_path):
    with ZipFile(zip_path) as archive:
        names = archive.namelist()
        require(names.count("bundle/release-manifest.json") == 1,
                "Windows ZIP must contain exactly one release manifest")
        raw = archive.read("bundle/release-manifest.json")
        value = json.loads(raw)
    return value, hashlib.sha256(raw).hexdigest()


def write_windows_receipt(producer_receipt, zip_path, output, *, identity):
    producer = read_json(producer_receipt)
    require(producer.get("schema") == SCHEMA and producer.get("kind") == PRODUCER_KIND,
            "Not a CI producer receipt")
    identity = _identity(identity)
    require(all(identity.values()), "Windows build receipt requires full run identity")
    require_identity(producer, identity)
    manifest, manifest_sha = _windows_manifest(zip_path)
    require(manifest.get("schema") == 2 and manifest.get("sourceVersion") == producer.get("sourceVersion"),
            "Windows ZIP source differs from the sealed producer")
    value = {"schema": SCHEMA, "kind": WINDOWS_KIND, **identity,
             "sourceVersion": producer["sourceVersion"], "manifestSha256": manifest_sha,
             "zip": {"name": Path(zip_path).name, **_file_identity(zip_path)}}
    write_json(output, value)
    return value


def verify_windows_zip(build_receipt, zip_path, producer_receipt, *, identity=None):
    build_receipt = read_json(build_receipt)
    require(build_receipt.get("schema") == SCHEMA and build_receipt.get("kind") == WINDOWS_KIND,
            "Not a CI Windows build receipt")
    if identity is not None:
        require_identity(build_receipt, identity, "Windows build")
    producer = read_json(producer_receipt)
    require(producer.get("schema") == SCHEMA and producer.get("kind") == PRODUCER_KIND,
            "Not a CI producer receipt")
    if identity is not None:
        require_identity(producer, identity)
    require(build_receipt.get("sourceVersion") == producer.get("sourceVersion"),
            "Windows build source differs from the producer")
    actual = _file_identity(zip_path)
    expected = build_receipt.get("zip") or {}
    require(actual["sha256"] == expected.get("sha256") and actual["size"] == expected.get("size"),
            "Windows ZIP differs from the sealed build receipt")
    manifest, manifest_sha = _windows_manifest(zip_path)
    require(manifest.get("schema") == 2 and manifest.get("sourceVersion") == producer.get("sourceVersion"),
            "Windows ZIP source differs from the producer")
    require(build_receipt.get("manifestSha256") == manifest_sha,
            "Windows ZIP manifest differs from the build receipt")
    return build_receipt, producer, manifest


def verify_contract_receipt(receipt, suite, zip_path, build_receipt, producer_receipt, *, identity=None):
    receipt = read_json(receipt)
    build, producer, manifest = verify_windows_zip(build_receipt, zip_path, producer_receipt, identity=identity)
    require(receipt.get("schema") == SCHEMA and receipt.get("suite") == suite,
            f"Not a {suite} Windows contract receipt")
    require(REQUIRED[suite].issubset(receipt.get("checks", [])),
            f"Incomplete {suite} Windows contract evidence")
    require(receipt.get("packageSha256") == sha(zip_path),
            f"{suite} evidence belongs to a different Windows ZIP")
    require(receipt.get("sourceVersion") == producer.get("sourceVersion"),
            f"{suite} evidence belongs to a different source")
    require(receipt.get("manifestSha256") == build["manifestSha256"],
            f"{suite} evidence belongs to a different manifest")
    require(receipt.get("releaseId") == manifest.get("releaseId"),
            f"{suite} evidence belongs to a different release")
    return receipt


def verify_required_jobs(needs, expected):
    needs = needs if isinstance(needs, dict) else read_json(needs)
    expected = set(expected)
    results = {name: value.get("result") if isinstance(value, dict) else None
               for name, value in needs.items()}
    missing = sorted(expected - set(results))
    require(not missing, "Missing from verified.needs: " + ", ".join(missing))
    failed = {name: results[name] for name in sorted(expected) if results.get(name) != "success"}
    require(not failed, "Unsuccessful checks: " + ", ".join(f"{name}={result}" for name, result in failed.items()))
    return results


def load_workflow(path):
    """Load the workflow with PyYAML when available, otherwise the CI's Ruby YAML."""
    try:
        import yaml
    except ModuleNotFoundError:
        import subprocess
        output = subprocess.check_output(
            ["ruby", "-ryaml", "-rjson", "-e",
             "puts JSON.generate(YAML.safe_load(File.read(ARGV[0])))", str(path)])
        return json.loads(output)
    return yaml.safe_load(Path(path).read_text(encoding="utf-8"))


def expected_jobs(workflow, current_job):
    """Return the jobs the final gate must wait for.

    ``verified`` names its required dependencies explicitly so an optional job (for example
    a cache warmer that uses the network) can run without becoming a release gate.
    """
    jobs = workflow["jobs"]
    declared = jobs.get(current_job, {}).get("needs")
    if declared is None:
        return sorted(set(jobs) - {current_job})
    declared = {declared} if isinstance(declared, str) else set(declared)
    return sorted(declared - {current_job})


def single_zip(path):
    path = Path(path)
    if path.is_dir():
        candidates = sorted(path.glob("*.zip"))
        require(len(candidates) == 1, "Expected exactly one final Windows ZIP")
        path = candidates[0]
    require(path.is_file() and not path.is_symlink(), "Final Windows ZIP is missing")
    return path


def write_verified_receipt(results, producer_receipt, zip_path, release_apk, output, *, identity=None):
    """Write the small, deterministic receipt the release host consumes."""
    producer = read_json(producer_receipt)
    expected_identity = _identity(identity or {})
    commit = expected_identity.get("commit") or producer.get("commit")
    require(commit, "Verified receipt requires a commit")
    source_version = producer.get("sourceVersion")
    require(HASH.fullmatch(str(source_version)) is not None,
            "Verified receipt requires the producer source digest")
    zip_path = single_zip(zip_path)
    release_apk = Path(release_apk)
    require(release_apk.is_file() and not release_apk.is_symlink(),
            f"Missing release artifact: {release_apk}")
    require(apk_source_version(release_apk) == source_version,
            "Release APK was compiled from a different source")
    artifacts = {zip_path.name: _file_identity(zip_path),
                 release_apk.name: {**_file_identity(release_apk), "signed": False}}
    value = {"schema": SCHEMA, "kind": VERIFIED_KIND, "commit": commit,
             "sourceVersion": source_version, "artifacts": artifacts,
             "jobs": dict(sorted(results.items()))}
    write_json(output, value)
    return value


def final_verify(workflow_path, needs_path, current_job, producer_receipt, build_receipt,
                 zip_path, package_receipt, interactive_receipt, output, *, identity=None,
                 release_apk=None, receipt_output=None):
    workflow = load_workflow(workflow_path)
    results = verify_required_jobs(read_json(needs_path), expected_jobs(workflow, current_job))
    zip_path = single_zip(zip_path)
    package = verify_contract_receipt(package_receipt, "Package", zip_path, build_receipt,
                                      producer_receipt, identity=identity)
    interactive = verify_contract_receipt(interactive_receipt, "Interactive", zip_path, build_receipt,
                                          producer_receipt, identity=identity)
    joined = verify_windows_receipts([package, interactive])
    require(joined.get("packageSha256") == sha(zip_path), "Joined evidence is not for the final ZIP")
    require(joined.get("sourceVersion") == read_json(producer_receipt).get("sourceVersion"),
            "Joined evidence is not for the producer source")
    write_json(output, joined)
    receipt = None
    if receipt_output is not None:
        require(release_apk is not None, "Verified receipt requires the release APK")
        receipt = write_verified_receipt(results, producer_receipt, zip_path, release_apk,
                                         receipt_output, identity=identity)
    return {"results": results, "verified": joined, "receipt": receipt}


def _identity_args(parser):
    parser.add_argument("--run-id", default=os.environ.get("GITHUB_RUN_ID"))
    parser.add_argument("--run-attempt", default=os.environ.get("GITHUB_RUN_ATTEMPT"))
    parser.add_argument("--commit", default=os.environ.get("GITHUB_SHA"))
    parser.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY"))


def _identity_from(args):
    return {"runId": args.run_id, "runAttempt": args.run_attempt,
            "commit": args.commit, "repository": args.repository}


def main(argv=None):
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)

    producer = commands.add_parser("producer")
    producer.add_argument("--inputs", required=True, type=Path)
    producer.add_argument("--debug-apk", required=True, type=Path)
    producer.add_argument("--test-apk", required=True, type=Path)
    producer.add_argument("--release-apk", type=Path)
    producer.add_argument("--output", required=True, type=Path)
    producer.add_argument("--job", default="build-freeze")
    _identity_args(producer)

    consumer = commands.add_parser("consumer")
    consumer.add_argument("--receipt", required=True, type=Path)
    consumer.add_argument("--artifact", action="append", default=[], metavar="NAME=PATH")
    _identity_args(consumer)

    windows = commands.add_parser("windows-build")
    windows.add_argument("--producer", required=True, type=Path)
    windows.add_argument("--zip", required=True, type=Path)
    windows.add_argument("--output", required=True, type=Path)
    _identity_args(windows)

    windows_consumer = commands.add_parser("windows-consumer")
    windows_consumer.add_argument("--zip", required=True, type=Path)
    windows_consumer.add_argument("--build-receipt", required=True, type=Path)
    windows_consumer.add_argument("--producer", required=True, type=Path)
    _identity_args(windows_consumer)

    contract = commands.add_parser("windows-contract")
    contract.add_argument("--receipt", required=True, type=Path)
    contract.add_argument("--suite", required=True, choices=sorted(REQUIRED))
    contract.add_argument("--zip", required=True, type=Path)
    contract.add_argument("--build-receipt", required=True, type=Path)
    contract.add_argument("--producer", required=True, type=Path)
    _identity_args(contract)

    final = commands.add_parser("final")
    final.add_argument("--workflow", required=True, type=Path)
    final.add_argument("--needs", required=True, type=Path)
    final.add_argument("--current-job", required=True)
    final.add_argument("--producer", required=True, type=Path)
    final.add_argument("--build-receipt", required=True, type=Path)
    final.add_argument("--zip", required=True, type=Path)
    final.add_argument("--release-apk", type=Path)
    final.add_argument("--package", required=True, type=Path)
    final.add_argument("--interactive", required=True, type=Path)
    final.add_argument("--output", required=True, type=Path)
    final.add_argument("--receipt", type=Path)
    _identity_args(final)

    args = parser.parse_args(argv)
    identity = _identity_from(args)
    if args.command == "producer":
        write_producer_receipt(args.inputs, args.debug_apk, args.test_apk, args.output,
                               identity=identity, job=args.job, release_apk=args.release_apk)
    elif args.command == "consumer":
        artifacts = {}
        for row in args.artifact:
            name, path = row.split("=", 1)
            artifacts[name] = Path(path)
        verify_consumer(args.receipt, artifacts, identity=identity)
    elif args.command == "windows-build":
        write_windows_receipt(args.producer, args.zip, args.output, identity=identity)
    elif args.command == "windows-consumer":
        verify_windows_zip(args.build_receipt, args.zip, args.producer, identity=identity)
    elif args.command == "windows-contract":
        verify_contract_receipt(args.receipt, args.suite, args.zip, args.build_receipt,
                                args.producer, identity=identity)
    else:
        final_verify(args.workflow, args.needs, args.current_job, args.producer, args.build_receipt,
                     args.zip, args.package, args.interactive, args.output, identity=identity,
                     release_apk=args.release_apk, receipt_output=args.receipt)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
