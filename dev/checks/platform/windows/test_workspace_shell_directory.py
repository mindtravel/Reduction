"""Run in WSL from a Windows-mounted checkout with its installed Bubblewrap."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[4]
SUPERVISOR = ROOT / "plugin/harness/agent-company/jvm/resources/card-cli/sandbox.py"


class WorkspaceDirectoryTest(unittest.TestCase):
    def test_native_directory_spelling_and_binding(self):
        with tempfile.TemporaryDirectory(dir=Path.cwd()) as folder:
            base = Path(folder).resolve()
            ticket = base / "ticket"
            private = base / "private-tools"
            inputs = private / ".shell-input-fixture"
            ticket.mkdir()
            inputs.mkdir(parents=True)
            for target, expected in [(ticket, 0), (private, 125)]:
                with self.subTest(target=target.name):
                    windows_path = subprocess.check_output(
                        ["wslpath", "-w", str(target)], text=True).strip()
                    request = dict(input=str(inputs), work=str(ticket), privateTools=str(private),
                                   nativeWork=True, private=[], timeoutSeconds=10,
                                   command='test "$DSH_SUPERAGENT_DIR" = "$PWD"',
                                   environment={"DSH_SUPERAGENT_DIR": windows_path},
                                   outputMarker="directory-check", exitToken="fixture-token")
                    command = ["systemd-run", "--user", "--scope", "--quiet", "--property=TasksMax=32",
                               "--property=MemoryMax=384M", sys.executable, "-I", str(SUPERVISOR)]
                    with subprocess.Popen(command,
                                          stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                          stderr=subprocess.PIPE, text=True) as process:
                        process.stdin.write(json.dumps(request) + "\n")
                        process.stdin.flush()
                        try:
                            code = process.wait(timeout=20)
                        except subprocess.TimeoutExpired:
                            process.stdin.close()
                            process.wait(timeout=15)
                            raise
                        stdout, stderr = process.stdout.read(), process.stderr.read()
                        self.assertEqual(expected, code, stderr)
                        if expected == 0:
                            self.assertIn("READY", stdout)
                            self.assertIn("EXIT fixture-token ", stdout)
                        else:
                            self.assertIn("differs from the execution root", stderr)
                            self.assertNotIn("READY", stdout)


if __name__ == "__main__":
    unittest.main()
