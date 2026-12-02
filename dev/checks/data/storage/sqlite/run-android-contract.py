"""Run the isolated SQLite/core APK on an explicitly selected emulator."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--adb", required=True)
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--build", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("This isolated check requires an emulator serial")
    build = json.loads((args.build / "build-result.json").read_text(encoding="utf-8-sig"))
    package = build["package"]
    if not re.fullmatch(r"com\.mindtravel\.reduction\.sqlcontract\.[a-z][a-z0-9]*", package):
        raise ValueError("Unexpected test package")
    if args.output.exists():
        raise ValueError("Use a new evidence output directory")
    args.output.mkdir(parents=True)
    apk = args.build / "contract.apk"
    digest = lambda file: hashlib.sha256(file.read_bytes()).hexdigest()
    if digest(apk) != build["sha256"]:
        raise ValueError("The built APK changed")
    command = [args.adb, "-P", str(args.port), "-s", args.serial]
    commands = []

    def adb(*tail, timeout=30, require_success=True):
        result = subprocess.run(command + list(tail), capture_output=True, timeout=timeout)
        commands.append({"arguments": list(tail), "exitCode": result.returncode,
                         "stdout": result.stdout.decode("utf-8", "replace"),
                         "stderr": result.stderr.decode("utf-8", "replace")})
        if require_success and result.returncode:
            raise RuntimeError(commands[-1])
        return result.stdout.decode("utf-8", "replace")

    def package_path():
        value = adb("shell", "pm", "path", package, require_success=False)
        if commands[-1]["exitCode"] not in (0, 1) or commands[-1]["stderr"].strip():
            raise RuntimeError(commands[-1])
        return value

    owned = False
    report = {"status": "failed", "build": build, "serial": args.serial}
    try:
        if adb("get-state").strip() != "device" or adb("shell", "getprop", "sys.boot_completed").strip() != "1":
            raise RuntimeError("Selected emulator is not booted")
        report["device"] = {"sdk": adb("shell", "getprop", "ro.build.version.sdk").strip(),
                            "abi": adb("shell", "getprop", "ro.product.cpu.abi").strip()}
        if "package:" in package_path():
            raise RuntimeError("Test package already exists; do not overwrite unknown installed bytes")
        if "Success" not in adb("install", str(apk), timeout=60):
            raise RuntimeError("Test APK install did not succeed")
        owned = True
        installed = [line[len("package:"):] for line in package_path().splitlines()
                     if line.startswith("package:")]
        if len(installed) != 1:
            raise RuntimeError("Expected one test APK")
        adb("pull", installed[0], str(args.output / "installed.apk"))
        report["installedSha256"] = digest(args.output / "installed.apk")
        if report["installedSha256"] != build["sha256"]:
            raise RuntimeError("Installed APK differs from the built APK")
        output = adb("shell", "am", "instrument", "-w", "-r",
                     package + "/com.mindtravel.reduction.sqlcontract.SqliteContractInstrumentation",
                     timeout=90, require_success=False)
        (args.output / "instrumentation.log").write_text(output, encoding="utf-8")
        actual_text = adb("exec-out", "run-as", package, "cat", "files/sqlite-contract-result.json")
        (args.output / "native-result.json").write_text(actual_text, encoding="utf-8")
        actual = json.loads(actual_text)
        report["native"] = actual
        methods = re.findall(r"@Test fun (sa\w+)\(", (args.build / "source/SuperAgentCoreReplayContract.kt").read_text(encoding="utf-8"))
        expected = {f"SQL{i:02}" for i in range(1, 16)}
        expected.update(prefix + method for prefix in ("memory:", "sqlite:") for method in methods)
        if len(expected) != 55 or actual["count"] != 55 or set(actual["checks"]) != expected or len(actual["checks"]) != 55:
            raise RuntimeError("Native check coverage is incomplete")
        expected_inputs = json.loads((args.build / "inputs.json").read_text(encoding="utf-8-sig"))
        if actual["sourceManifest"]["inputs"] != expected_inputs:
            raise RuntimeError("Embedded source inventory differs from the build")
        if actual["status"] != "passed" or actual["package"] != package or actual["backend"] != "android-native-sqlite":
            raise RuntimeError("Native tests did not pass")
        report["status"] = "passed"
    except Exception as failure:
        report["error"] = str(failure)
    finally:
        if owned:
            try:
                removed = adb("uninstall", package)
                report["testPackageRemoved"] = "Success" in removed and "package:" not in package_path()
                if not report["testPackageRemoved"]:
                    report["status"] = "failed"
            except Exception as failure:
                report["cleanupError"] = str(failure)
                report["status"] = "failed"
        (args.output / "commands.json").write_text(json.dumps(commands, indent=2, ensure_ascii=False), encoding="utf-8")
        (args.output / "run-result.json").write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    print(json.dumps({"status": report["status"], "output": str(args.output),
                      "count": report.get("native", {}).get("count"), "error": report.get("error")},
                     ensure_ascii=False))
    if report["status"] != "passed":
        raise SystemExit(1)


if __name__ == "__main__":
    main()
