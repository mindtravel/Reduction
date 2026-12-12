"""Exercise the Android SSH launcher's actual bubblewrap namespace on its Linux execution host."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import unittest
import uuid


SCRIPT = next(parent for parent in Path(__file__).resolve().parents if (parent / 'settings.gradle.kts').is_file()) / "dev/fixtures/harness/run-agent-fixture.sh"


@unittest.skipUnless(shutil.which("bwrap"), "requires the Linux execution host with bubblewrap")
class ArtifactLauncherTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        staff = self.root / ".opencode/bin/opencode"
        staff.parent.mkdir(parents=True)
        staff.write_text('#!/bin/sh\nset -eu\nprintf evidence > "$HOME/.reduction-result/proof.txt"\n')
        staff.chmod(0o755)
        self.env = dict(os.environ, HOME=str(self.root), AGENT_KEY="test", AGENT_DIRECTORIES="[]",
                        AGENT_OUTPUTS="result/proof.txt", AGENT_ENGINE="opencode",
                        AGENT_MODEL="test/test", REDUCTION_AGENT_SYSTEMD="0")
        self.attempt = "attempt-" + str(uuid.uuid4())
        self.folder = "~/reduction-agents/artifact-test"

    def call(self, *args):
        return subprocess.run(["sh", str(SCRIPT), *args], env=self.env, text=True, capture_output=True,
                              timeout=20, check=True)

    def test_collected_digest_comes_from_actual_file(self):
        start = self.call("start", "plan", self.folder, "Produce the receipt", self.attempt)
        self.assertEqual(start.stdout.strip(), "RUN " + self.attempt, start.stderr)
        for _ in range(50):
            status = self.call("status", self.folder, self.attempt).stdout
            if "STATE done" in status:
                break
            time.sleep(.1)
        self.assertIn("STATE done 0", status)
        self.assertIn("ARTIFACT " + hashlib.sha256(b"evidence").hexdigest() + " result/proof.txt", status)

    def test_read_only_result_is_rejected_before_staff_starts(self):
        real_bwrap = shutil.which("bwrap")
        tools_dir = self.root / "injected"
        tools_dir.mkdir()
        shim = tools_dir / "bwrap"
        shim.write_text(
            "#!/usr/bin/python3\nimport os, sys\na = sys.argv[1:]\n"
            "for i, arg in enumerate(a[:-2]):\n"
            "    if arg == '--bind' and a[i + 2].endswith('/.reduction-result'):\n"
            "        a[i] = '--ro-bind'\n"
            f"os.execv({real_bwrap!r}, [{real_bwrap!r}] + a)\n")
        shim.chmod(0o755)
        self.env["PATH"] = str(tools_dir) + os.pathsep + self.env["PATH"]
        start = self.call("start", "plan", self.folder, "Produce the receipt", self.attempt)
        self.assertIn("NOT_STARTED OUTPUT_NOT_WRITABLE", start.stdout)
        self.assertFalse(any(self.root.rglob("pid")))
        self.assertFalse(any(self.root.rglob("proof.txt")))

    def android_fixture(self, booted):
        sdk_fixture = tempfile.TemporaryDirectory(prefix="reduction-test-sdk-", dir=Path.home())
        self.addCleanup(sdk_fixture.cleanup)
        sdk = Path(sdk_fixture.name)
        adb = sdk / "platform-tools/adb"
        adb.parent.mkdir(parents=True)
        adb.write_text(
            '#!/bin/sh\nset -eu\n[ "$1" = "-s" ] && [ "$2" = "emulator-5568" ] || exit 4\n'
            'case "$3" in get-state) echo device ;; shell) printf "%s\\r\\n" ' + str(int(booted)) +
            ' ;; *) exit 5 ;; esac\n')
        adb.chmod(0o755)
        self.env.update(ANDROID_HOME=str(sdk), AGENT_REQUIRED_TOOLS="adb,android-device",
                        AGENT_ANDROID_SERIAL="emulator-5568",
                        AGENT_DIRECTORIES=json.dumps([{"path": str(sdk), "writable": False}]))

    def test_device_preflight_runs_inside_sandbox_for_exact_serial(self):
        self.android_fixture(booted=True)
        start = self.call("start", "plan", self.folder, "Produce the receipt", self.attempt)
        self.assertEqual("RUN " + self.attempt, start.stdout.strip(), start.stderr)
        self.assertIn("ANDROID_DEVICE_READY emulator-5568",
                      next(self.root.rglob("capability-probe.log")).read_text())
        for _ in range(50):
            if "STATE done" in self.call("status", self.folder, self.attempt).stdout:
                break
            time.sleep(.1)

    def test_unbooted_selected_device_does_not_start_staff(self):
        self.android_fixture(booted=False)
        start = self.call("start", "plan", self.folder, "Produce the receipt", self.attempt)
        self.assertIn("NOT_STARTED ANDROID_DEVICE_NOT_READY", start.stdout)
        self.assertIn("emulator-5568", start.stdout)
        self.assertFalse(any(self.root.rglob("pid")))

    def test_adb_installed_outside_grants_is_unavailable_inside_sandbox(self):
        self.android_fixture(booted=True)
        self.env["AGENT_DIRECTORIES"] = "[]"
        reply = self.call("start", "plan", self.folder, "Produce the receipt", self.attempt)
        self.assertIn("NOT_STARTED TOOL_UNAVAILABLE", reply.stdout)
        self.assertFalse(any(self.root.rglob("pid")))


if __name__ == "__main__":
    unittest.main()
