"""Test the packaged WebView on a disposable AVD, or sample the skin design of an installed USB debug preview."""
import argparse
import base64
import hashlib
import json
from pathlib import Path
import re
import subprocess


def check_skin_samples(first, second, pull_png):
    if first["pid"] == second["pid"]:
        raise ValueError("The restart phase reused the first app process")
    rows = first["samples"] + second["samples"]
    labels = ["paper", "white_minimal", "black_minimal", "restart-classic", "restored-paper"]
    if [row["label"] for row in rows] != labels:
        raise ValueError("The two skin phases did not return the expected samples")
    if len({row["launcher"] for row in rows[:3]}) != 3:
        raise ValueError("The system resolved the same launcher for different skins")
    if rows[0]["launcher"] != rows[4]["launcher"] or rows[2]["launcher"] != rows[3]["launcher"]:
        raise ValueError("Launcher resolution did not survive restart or switching back")
    driver = "visible-webview-click"
    if any(row.get("settingsOpenDriver") != driver or row.get("settingsCloseDriver") != driver for row in rows):
        raise ValueError("The packaged WebView Settings controls were not exercised")
    deltas = {}
    for kind in ("logo", "icon", "pet"):
        signatures = []
        for row in rows:
            signature = base64.b64decode(row.pop(kind), validate=True)
            if len(signature) != 12 * 12 * 4 or len({signature[i:i + 4] for i in range(0, len(signature), 4)}) < 3:
                raise ValueError(f"Missing visual sample for {row['label']} {kind}")
            signatures.append(signature)
            filename = f"skin-{row['label']}-{kind}.png"
            pull_png(filename)
            row[kind] = filename
        # Ignore tiny animation/antialiasing shifts. Compare each rendered surface independently.
        for left, right, same in ((0, 1, False), (0, 2, False), (1, 2, False), (2, 3, True), (0, 4, True)):
            delta = sum(abs(a - b) for a, b in zip(signatures[left], signatures[right])) / len(signatures[left])
            deltas[f"{kind}:{labels[left]}/{labels[right]}"] = round(delta, 2)
            if (same and delta > 3.0) or (not same and delta < 5.0):
                raise ValueError(f"Unexpected {kind} distance for {labels[left]} / {labels[right]}: {delta:.2f}")
    return {"status": "passed", "samples": rows, "meanChannelDifferences": deltas}


def check_settings_migration(native):
    expected = {"encrypted", "plain", "keysets-only", "malformed"}
    scenarios = native.get("scenarios", [])
    if (native.get("status") != "passed" or not isinstance(scenarios, list)
            or len(scenarios) != len(expected) or {row["name"] for row in scenarios} != expected):
        raise ValueError("Expected all four Android settings migration scenarios")
    for row in scenarios:
        malformed = row["name"] == "malformed"
        if (row.get("status") != "passed" or row.get("deviceRecord") is not (not malformed)
                or row.get("upgradeWarning") is not malformed):
            raise ValueError(f"Unexpected migration result for {row['name']}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--node", default="node", help="Node.js executable for the Android voice guard")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--adb-port", type=int)
    parser.add_argument("--avd-name", default="ReductionUiCheck", help="Expected disposable AVD name")
    parser.add_argument("--case", choices=("ui-webview", "skin-appearance", "settings-migration"), default="ui-webview")
    parser.add_argument("--installed-usb", action="store_true",
                        help="Sample the already installed debug and test APKs on USB; both must match the supplied files")
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--previous-apk", type=Path,
                        help="Start a skin check with a same-signed previous debug APK on a clean disposable AVD")
    parser.add_argument("--test-apk", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    if args.installed_usb and args.case != "skin-appearance":
        parser.error("--installed-usb is available for the skin design check")
    if args.previous_apk and (args.installed_usb or args.case != "skin-appearance"):
        parser.error("An upgrade fixture is only supported for skin checks on a disposable AVD")
    if not args.installed_usb and not re.fullmatch(r"emulator-[0-9]+", args.serial):
        parser.error("Use the serial of the disposable ReductionUiCheck AVD")

    adb_port = args.adb_port if args.adb_port is not None else 5037
    if not 1 <= adb_port <= 65535:
        parser.error("The ADB server port must be between 1 and 65535")
    transport = [args.adb, "-P", str(adb_port), "-s", args.serial]

    def adb(*command):
        process = subprocess.run([*transport, *command], encoding="utf-8", errors="replace",
                                 stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=150)
        if process.returncode:
            raise RuntimeError(f"adb {command[0]} exited {process.returncode}\n{process.stdout}")
        return process.stdout

    if args.installed_usb:
        physical = subprocess.check_output([*transport[:-2], "-d", "get-serialno"], encoding="utf-8", timeout=10).strip()
        if physical != args.serial or adb("shell", "getprop", "ro.kernel.qemu").strip() == "1":
            parser.error("The selected serial must be the connected USB phone")
    elif adb("emu", "avd", "name").splitlines()[0].strip() != args.avd_name:
        parser.error("The selected emulator does not match the expected AVD name")
    args.output.mkdir(parents=True, exist_ok=True)
    if any(args.output.iterdir()):
        parser.error("Choose an empty evidence directory")
    report = {"status": "running", "target": "physical USB preview" if args.installed_usb else args.avd_name}
    receipt = args.output / "report.json"
    with receipt.open("x", encoding="utf-8") as f:
        json.dump(report, f)

    package = "com.mindtravel.deepseekassistant.debug"
    voice_state = args.output / "voice-guard.json"
    voice_receipt = report["voiceGuard"] = {"evidence": voice_state.name}
    voice_owned = False
    failure = None

    def voice_guard(phase):
        guard = Path(__file__).with_name("android-voice-guard.mjs")
        command = [args.node, str(guard), phase, "--adb", args.adb, "--port", str(adb_port),
                   "--serial", args.serial, "--package", package, "--state", str(voice_state)]
        if phase == "after":
            command.append("--cleanup-owned")
        completed = subprocess.run(command, capture_output=True, text=True, timeout=30)
        state = json.loads(voice_state.read_text(encoding="utf-8")) if voice_state.is_file() else {}
        section = state.get("before", {}) if phase == "before" else (state.get("cleanupAttempts") or [{}])[-1]
        status = section.get("status", "failed")
        voice_receipt["baseline" if phase == "before" else "cleanup"] = status
        if phase == "before" and status == "busy":
            raise RuntimeError("The target already has microphone or voice activity. No sampling was started.")
        if completed.returncode or status != "idle":
            raise RuntimeError(section.get("error", f"Android voice guard failed in {phase}"))

    try:
        voice_guard("before")
        if args.previous_apk:
            if f"package:{package}" in adb("shell", "pm", "list", "packages", package).splitlines():
                raise ValueError("Start the upgrade fixture on a disposable AVD without the debug app installed")
            voice_owned = True
            adb("install", "-g", "-t", str(args.previous_apk))
            previous = adb("shell", "cmd", "package", "resolve-activity", "--brief", "-a", "android.intent.action.MAIN",
                           "-c", "android.intent.category.LAUNCHER", package).strip().splitlines()[-1]
            if not re.fullmatch(re.escape(package) + r"/[\w.$]+", previous):
                raise ValueError(f"The previous APK has no launcher for {package}")
            old_uid = adb("shell", "pm", "list", "packages", "-U", package).splitlines()
            report["upgrade"] = {"previousApkSha256": hashlib.sha256(args.previous_apk.read_bytes()).hexdigest(),
                                 "previousLauncher": previous}
        for apk, field, app_id in [(args.apk, "apkSha256", package), (args.test_apk, "testApkSha256", package + ".test")]:
            report[field] = hashlib.sha256(apk.read_bytes()).hexdigest()
            if args.installed_usb:
                paths = adb("shell", "pm", "path", app_id).splitlines()
                base = next((p.removeprefix("package:") for p in paths
                             if re.fullmatch(r"package:/data/app/[\w~.=/+-]+/base\.apk", p)), None)
                if not base or adb("shell", "sha256sum", base).split()[0] != report[field]:
                    raise ValueError(f"Installed APK differs from supplied file: {app_id}")
            else:
                voice_owned = True
                adb("install", "-r", "-g", "-t", str(apk))

        if args.previous_apk:
            current_uid = adb("shell", "pm", "list", "packages", "-U", package).splitlines()
            if not any(line.startswith(f"package:{package} uid:") and line in current_uid for line in old_uid):
                raise ValueError("The update did not preserve the previous app UID")
            result = adb("shell", "am", "start", "-W", "-a", "android.intent.action.MAIN",
                         "-c", "android.intent.category.LAUNCHER", "-n", previous)
            if not re.search(r"(?m)^Status: ok$", result):
                raise ValueError("The previous explicit launcher intent failed after updating\n" + result)
            report["upgrade"].update(uidPreserved=True, previousIntentOpened=True)

        def instrument(case, log):
            nonlocal voice_owned
            voice_owned = True
            text = adb("shell", "am", "instrument", "-w", "-e", "case", case,
                       f"{package}.test/com.mindtravel.reduction.platform.android.CardRenderInstrumentation")
            (args.output / log).write_text(text, encoding="utf-8")
            result = re.search(r"^INSTRUMENTATION_RESULT: result=(\{[^\r\n]*\})$", text, re.MULTILINE)
            if not result or not re.search(r"^INSTRUMENTATION_CODE: -1$", text, re.MULTILINE):
                raise RuntimeError("Android instrumentation failed\n" + text)
            return json.loads(result[1])

        if args.case == "skin-appearance":
            def pull_png(name):
                data = subprocess.check_output([*transport, "exec-out", "run-as", package,
                                                "cat", "cache/" + name], timeout=15)
                if not data.startswith(b"\x89PNG\r\n\x1a\n"):
                    raise ValueError(f"Missing native bitmap {name}")
                (args.output / name).write_bytes(data)

            if not args.installed_usb:
                adb("shell", "appops", "set", package, "SYSTEM_ALERT_WINDOW", "allow")
            first = instrument(args.case, "skin-change.txt")
            adb("shell", "am", "force-stop", package)
            second = instrument("skin-appearance-restart", "skin-restart.txt")
            report.update(check_skin_samples(first, second, pull_png))
            pull_png("skin-comparison.png")
            report["comparison"] = "skin-comparison.png"
        else:
            native = instrument(args.case, "instrumentation.txt")
            if args.case == "settings-migration":
                check_settings_migration(native)
            elif native["status"] != "passed" or not 0 < native["scaleBefore"] * 1.5 < native["scaleAfter"]:
                raise ValueError("Expected a successful native pinch")
            report.update(native)
    except BaseException as error:
        failure = error
        report.update(status="skipped" if voice_receipt.get("baseline") == "busy" else "failed", error=str(error))
        raise
    finally:
        cleanup_error = None
        if voice_owned:
            try:
                voice_guard("after")
            except BaseException as error:
                cleanup_error = error
                voice_receipt.update(cleanup="failed", cleanupError=str(error))
                report["status"] = "failed"
        receipt.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        if cleanup_error is not None and failure is None:
            raise cleanup_error
    if args.case == "skin-appearance":
        print("PASS visible WebView Settings controls, skin change, process restart and restore on logo, launcher icon and floating pet")
    elif args.case == "settings-migration":
        print("PASS Android settings migration:", ", ".join(row["name"] for row in report["scenarios"]))
    else:
        print("PASS Android WebView", report["webView"], "pinch scale", report["scaleBefore"], "→", report["scaleAfter"])
    print(receipt)


if __name__ == "__main__":
    main()
