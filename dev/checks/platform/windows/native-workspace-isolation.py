"""Observe the Windows supervisor directly. Pass an x64 Win32 probe built from the sibling C file."""
import argparse
import base64
import ctypes
from ctypes import wintypes
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import unittest
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parent))


parser = argparse.ArgumentParser()
parser.add_argument("--helper", required=True, type=Path)
parser.add_argument("--probe", required=True, type=Path)
parser.add_argument("--fixture-parent", required=True, type=Path, help="Local NTFS directory permitted for temporary sync roots")
options, tests = parser.parse_known_args()
helper, probe = options.helper.resolve(strict=True), options.probe.resolve(strict=True)
system = Path(os.environ["SystemRoot"], "System32")
kernel = ctypes.WinDLL("kernel32", use_last_error=True)
kernel.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
kernel.OpenProcess.restype = wintypes.HANDLE
kernel.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
kernel.CloseHandle.argtypes = [wintypes.HANDLE]


def alive(pid):
    handle = kernel.OpenProcess(0x00100000, False, pid)
    if not handle:
        if ctypes.get_last_error() == 87:
            return False
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        waited = kernel.WaitForSingleObject(handle, 0)
        if waited == 258:
            return True
        if waited == 0:
            return False
        raise ctypes.WinError(ctypes.get_last_error())
    finally:
        kernel.CloseHandle(handle)


class IsolationContract(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory(dir=options.fixture_parent.resolve(strict=True), prefix="Reduction-native-fixture-")
        self.addCleanup(self.folder.cleanup)
        self.base = Path(self.folder.name).resolve()
        self.uid = str(uuid.uuid4())
        privilege = subprocess.check_output([helper, "--sid", self.uid], text=True).strip()
        self.assertRegex(privilege, r"^S-1-15-2-(?:\d+-){6}\d+$")

        def acl(path, *arguments):
            subprocess.run([system / "icacls.exe", path, *arguments], stdout=subprocess.DEVNULL, check=True)

        self.worker = self.base / "只读程序"
        self.cwd = self.base / "工单 actual cwd"
        self.ro = self.base / "readonly"
        self.private = self.base / "private"
        for path in (self.worker, self.cwd, self.ro, self.private):
            path.mkdir()
        acl(self.base, "/grant", "*" + privilege + ":RX")
        for path in (self.worker, self.ro):
            acl(path, "/grant", "*" + privilege + ":(OI)(CI)RX")
        acl(self.cwd, "/grant", "*" + privilege + ":(OI)(CI)M")
        acl(self.cwd, "/setintegritylevel", "(OI)(CI)L")
        self.probe = self.worker / "worker.exe"
        shutil.copyfile(probe, self.probe)
        (self.ro / "input.txt").write_bytes(b"input")
        (self.private / "secret.txt").write_bytes(b"private")
        # A regular AppContainer can read this fixture via ALL APPLICATION PACKAGES.
        acl(self.private / "secret.txt", "/grant", "*S-1-15-2-1:RX")

    def start(self, argv, timeout=15000):
        request = self.base / "request.json"
        request.write_text(json.dumps(dict(cwd=str(self.cwd), argv=[str(self.probe), *map(str, argv)],
                                           environment={}, timeoutMs=timeout)), encoding="utf-8")
        proc = subprocess.Popen([helper, "run-spec", self.uid, request], stdin=subprocess.PIPE,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, creationflags=subprocess.CREATE_NO_WINDOW)
        def cleanup():
            if proc.poll() is None:
                proc.stdin.close()
                proc.wait(12)
            proc.stdin.close()
            proc.stdout.close()
            proc.stderr.close()
        self.addCleanup(cleanup)
        return proc

    def receipt(self, proc, cancelled=False):
        proc.wait(20)
        out, err = proc.stdout.read(), proc.stderr.read()
        self.assertEqual(proc.returncode, 0, err)
        record = json.loads(out)
        self.assertIs(record["treeExited"], True)
        self.assertIs(record["cancelled"], cancelled)
        self.assertEqual(record["pid"], proc.pid)
        self.assertNotIn(proc.pid, record["pids"])
        for pid in record["pids"]:
            self.assertFalse(alive(pid), f"Recorded process {pid} is still active")
        if not cancelled:
            self.assertEqual(record["exitCode"], 0, base64.b64decode(record["stderr"]))
        return record, base64.b64decode(record["stdout"]).decode("ascii")

    def test_token_readonly_private_and_actual_cwd(self):
        _, out = self.receipt(self.start(["files", self.ro / "input.txt", self.private / "secret.txt"]))
        self.assertIn("app=1 capabilities=0", out)
        self.assertIn("authorizedRead readonlyDenied privateDenied cwdWrite", out)
        self.assertEqual((self.cwd / "result.txt").read_bytes(), b"written")
        self.assertEqual((self.ro / "input.txt").read_bytes(), b"input")
        self.assertEqual((self.private / "secret.txt").read_bytes(), b"private")
        print(out.strip())

    def test_network_against_active_local_fixture(self):
        with socket.socket(socket.AF_INET) as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            listener.settimeout(1)
            port = str(listener.getsockname()[1])
            control = subprocess.check_output([self.probe, "network", port], text=True)
            self.assertIn("connected", control)
            listener.accept()[0].close()
            _, sandbox = self.receipt(self.start(["network", port]))
            self.assertRegex(sandbox, r"(?:winsockInit=10107|(?:connect|socket)Error=10013)")
            with self.assertRaises(TimeoutError):
                listener.accept()
            print("host=connected worker=" + sandbox.strip())

    def test_large_projected_source_only_fetches_selected_bytes(self):
        from workspace_projection_fixture import projected_files
        (self.ro / "input.txt").unlink()
        subprocess.run([system / "icacls.exe", self.ro, "/setintegritylevel", "(OI)(CI)L"], check=True, stdout=subprocess.DEVNULL)
        with projected_files(self.ro) as fetched:
            large = self.ro / "unopened.bin"
            self.assertEqual(large.stat().st_size, 17 << 30)
            self.assertEqual(fetched, [])
            _, out = self.receipt(self.start(["files", self.ro / "input.txt", self.private / "secret.txt"]))
            self.assertIn("authorizedRead readonlyDenied privateDenied cwdWrite", out)
            self.assertEqual(fetched, [("small", 0, 5)])
            self.assertEqual((self.cwd / "result.txt").read_bytes(), b"written")
            print("CFAPI logical bytes", large.stat().st_size, "source reads", fetched)

    def test_host_projection_control(self):
        from workspace_projection_fixture import projected_files
        (self.ro / "input.txt").unlink()
        with projected_files(self.ro) as fetched:
            self.assertEqual((self.ro / "unopened.bin").stat().st_size, 17 << 30)
            self.assertEqual(fetched, [])
            out = subprocess.check_output([sys.executable, "-I", "-c",
                "import sys;from pathlib import Path;sys.stdout.buffer.write(Path(sys.argv[1]).read_bytes())",
                self.ro / "input.txt"])
            self.assertEqual(out, b"input")
            self.assertEqual(fetched, [("small", 0, 5)])
            print("host CFAPI logical bytes", 17 << 30, "source reads", fetched)

    def waiting_worker(self):
        proc = self.start(["leaf"])
        marker = self.cwd / "leaf.pid"
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            if marker.exists() and marker.read_bytes():
                worker = int(marker.read_bytes())
                self.assertTrue(alive(worker))
                return proc, worker
            if proc.poll() is not None:
                self.receipt(proc)
                self.fail("Waiting worker exited without publishing its PID")
            time.sleep(0.01)
        self.fail("Waiting worker did not start")

    def test_eof_terminates_identified_worker(self):
        proc, worker = self.waiting_worker()
        proc.stdin.close()
        record, _ = self.receipt(proc, cancelled=True)
        self.assertIn(worker, record["pids"])
        self.assertFalse(alive(worker))
        self.assertFalse((self.cwd / "late.txt").exists())
        print("EOF killed worker", worker, "job PIDs", record["pids"])

    def test_kernel_stops_worker_if_supervisor_dies(self):
        proc, worker = self.waiting_worker()
        proc.kill()
        proc.wait(5)
        try:
            deadline = time.monotonic() + 5
            while alive(worker) and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertFalse(alive(worker))
            self.assertFalse((self.cwd / "late.txt").exists())
            print("kernel close killed worker", worker)
        finally:
            # The forcibly terminated broker cannot run finally. Remove only this fixture's private profile.
            remove = ctypes.WinDLL("userenv").DeleteAppContainerProfile
            remove.argtypes = [wintypes.LPCWSTR]
            remove.restype = ctypes.c_int32
            profile = "Reduction.Workspace." + uuid.UUID(self.uid).hex
            self.assertEqual(remove(profile), 0)

    def tree_ready(self, proc):
        started = time.monotonic()
        while time.monotonic() - started < 7:
            marker = self.cwd / "leaf.pid"
            if marker.exists() and marker.read_bytes():
                return tuple(int((self.cwd / name).read_text()) for name in ("root.pid", "leaf.pid"))
            if proc.poll() is not None:
                self.receipt(proc)
                self.fail("Worker exited without its descendant marker")
            time.sleep(0.01)
        self.fail("Worker and descendant did not both start")

    def test_cancellation_stops_active_root_and_child(self):
        proc = self.start(["tree", "wait"])
        pids = self.tree_ready(proc)
        self.assertTrue(all(alive(pid) for pid in pids))
        proc.stdin.close()
        receipt, _ = self.receipt(proc, cancelled=True)
        self.assertTrue(set(pids).issubset(receipt["pids"]))
        self.assertFalse((self.cwd / "late.txt").exists())
        print("cancelled process tree", pids)

    def test_normal_root_exit_stops_surviving_child(self):
        proc = self.start(["tree", "finish"])
        receipt, _ = self.receipt(proc)
        pids = tuple(int((self.cwd / name).read_text()) for name in ("root.pid", "leaf.pid"))
        self.assertTrue(set(pids).issubset(receipt["pids"]))
        self.assertFalse((self.cwd / "late.txt").exists())
        print("completed process tree", pids)


if __name__ == "__main__":
    unittest.main(argv=[sys.argv[0], *tests])
