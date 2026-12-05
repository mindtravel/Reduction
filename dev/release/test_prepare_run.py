"""Standard prepare/status entry points with disposable workers, home, logs, and seals."""
import json
import os
from pathlib import Path
import shlex
import signal
import subprocess
import tempfile
import time
import unittest
from unittest.mock import patch

import channels
import test_release_entry as entry_fixture


class StageTimingTest(unittest.TestCase):
    def test_stage_timing_reads_the_callers_journal_and_seals_its_own_receipt(self):
        with tempfile.TemporaryDirectory() as folder, \
                patch.dict(os.environ, {"REDUCTION_TIMING_EVIDENCE": folder + "/evidence"}):
            timing = channels.stage_timing()
            self.assertIsNotNone(timing)
            with timing.phase("prepare", parent=None):
                pass
            channels.seal_stage_timing(timing, "prepare", "passed")
            journal = Path(folder) / "evidence/phases.jsonl"
            receipt = json.loads((Path(folder) / "evidence/receipt.json").read_text())
            self.assertEqual(receipt["status"], "passed")
            names = [json.loads(line)["name"] for line in journal.read_text().splitlines()]
            self.assertIn("prepare", names)

    def test_stage_timing_stays_off_for_manual_stage_runs(self):
        with patch.dict(os.environ, {}, clear=True):
            self.assertIsNone(channels.stage_timing())


@unittest.skipUnless(os.name == "posix", "Linux release-host contract")
class PrepareRunTest(unittest.TestCase):
    def setUp(self):
        self.fixture = entry_fixture.ReleaseEntryTest("test_missing_or_invalid_identity_stops_before_external_actions")
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        self.root = self.fixture.root
        self.env = {**self.fixture.env,"FIXTURE_CONTROL":str(self.fixture.work/"control")}
        self.control = Path(self.env["FIXTURE_CONTROL"])
        self.control.mkdir()
        self.target = ["prepare","beta",self.fixture.version,"--candidate",self.fixture.candidate]
        worker = self.root/"dev/release/fixture_worker.py"
        worker.write_text("""import json, os, signal, sys, time
from pathlib import Path
from prepare_run import phase_writer
from release_state import atomic_json
_,channel,version,_,candidate = sys.argv[1:]
state = Path.home()/'.local/state/reduction/channels'
control = Path(os.environ['FIXTURE_CONTROL'])
progress = phase_writer(state,channel,version,candidate)
seal = state/channel/version/'seal.json'
if seal.is_file():
    progress('verify-seal')
    assert json.loads(seal.read_text())['candidate']==candidate
    sys.exit(0)
progress('android')
print('fixture platform stdout',flush=True)
print('fixture platform stderr',file=sys.stderr,flush=True)
atomic_json(control/'started.json',{'pid':os.getpid()})
deadline=time.monotonic()+20
while not (control/'next').is_file():
    if time.monotonic()>deadline:sys.exit(19)
    time.sleep(.025)
action=(control/'next').read_text()
if action=='interrupt':os.kill(os.getpid(),signal.SIGTERM)
progress('seal')
seal.parent.mkdir(parents=True,exist_ok=True)
atomic_json(seal,dict(channel=channel,version=version,candidate=candidate,code=123,android='a'*64))
""")
        (self.root/"dev/release/channels.sh").write_text(
            "#!/bin/sh\nexec /usr/bin/python3 -B "+shlex.quote(str(worker))+' "$@"\n')

    def run_entry(self,*args,success=True):
        result=self.fixture.run_entry(*args, **self.env)
        self.assertEqual(result.returncode==0,success,(result.stdout,result.stderr))
        return result

    def status(self):
        return json.loads(self.run_entry("status",*self.target).stdout)

    def wait_until(self, check):
        until=time.monotonic()+12
        while time.monotonic()<until:
            if value:=check():
                return value
            time.sleep(.025)
        self.fail("Fixture worker did not reach the expected durable state")

    def start(self):
        (self.control/"next").unlink(missing_ok=True)
        marker=self.control/"started.json"
        marker.unlink(missing_ok=True)
        child=subprocess.Popen(["bash",self.fixture.entry,*self.target],cwd=self.root,env=self.env,
                               stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        def cleanup():
            if not (self.control/"next").exists():
                (self.control/"next").write_text("interrupt")
            child.wait(timeout=25)
        self.addCleanup(cleanup)
        self.wait_until(marker.is_file)
        recorded=self.status()
        self.assertEqual(recorded["workerPid"],json.loads(marker.read_text())["pid"])
        self.assertTrue(recorded["workerRunning"] and recorded["supervisorRunning"])
        self.assertEqual(recorded["phase"],"android")
        return child,recorded

    def test_live_pid_duplicate_interrupt_and_archived_recovery(self):
        first,record=self.start()
        self.assertIn("platform stdout",Path(record["stdout"]).read_text())
        self.assertIn("platform stderr",Path(record["stderr"]).read_text())
        self.run_entry(*self.target,success=False)
        self.assertEqual(self.status()["runId"],record["runId"])
        (self.control/"next").write_text("interrupt")
        self.assertEqual(first.wait(timeout=12),143)
        self.assertEqual(self.status()["workerReturnCode"],-signal.SIGTERM)
        second,resumed=self.start()
        self.assertNotEqual(record["runId"],resumed["runId"])
        self.assertEqual(resumed["firstWorkerPid"],record["workerPid"])
        (self.control/"next").write_text("continue")
        self.assertEqual(second.wait(timeout=12),0)
        ready=self.status()
        self.assertEqual(ready["outcome"],"prepared")
        self.assertEqual(ready["seal"]["candidate"],self.fixture.candidate)
        self.assertEqual(json.loads(Path(record["runReceipt"]).read_text())["exitCode"],143)
        self.run_entry(*self.target)
        self.assertTrue(self.status()["reusedSeal"])
        self.assertEqual(self.status()["seal"],ready["seal"])

    def test_lost_supervisor_preserves_worker_lock_and_unknown_exit(self):
        parent,active=self.start()
        # Only signal the exact supervisor we launched in this disposable checkout.
        cmdline=(Path("/proc")/str(active["supervisorPid"])/"cmdline").read_bytes().split(b"\0")
        self.assertIn(os.fsencode(self.root/"dev/release/prepare_run.py"),cmdline)
        os.kill(active["supervisorPid"],signal.SIGKILL)
        self.assertNotEqual(parent.wait(timeout=12),0)
        orphan=self.status()
        self.assertFalse(orphan["supervisorRunning"])
        self.assertTrue(orphan["workerRunning"])
        self.run_entry(*self.target,success=False)
        (self.control/"next").write_text("continue")
        self.wait_until(lambda:not self.status()["workerRunning"])
        self.assertEqual(self.status()["observedState"],"unobserved-exit")
        self.run_entry(*self.target)
        final=self.status()
        self.assertTrue(final["reusedSeal"])
        old=json.loads(Path(active["runReceipt"]).read_text())
        self.assertIsNone(old["exitCode"])
        self.assertEqual(old["observedSeal"],final["seal"])

    def test_status_requires_the_requested_digest_and_rejects_misdirected_pointer(self):
        child,record=self.start()
        (self.control/"next").write_text("continue")
        self.assertEqual(child.wait(timeout=12),0)
        self.run_entry("status",*self.target[:-1],"b"*64,success=False)
        pointer=self.fixture.state/"prepare-runs"/"beta"/self.fixture.version/self.fixture.candidate/"latest.json"
        data=json.loads(pointer.read_text())
        data["candidate"]="b"*64
        pointer.write_text(json.dumps(data))
        result=self.run_entry("status",*self.target,success=False)
        self.assertIn("changed its target",result.stderr)

    def test_background_cannot_publish_or_fall_through_after_submission_failure(self):
        for name,body in (("systemctl","echo inactive"),("systemd-run","exit 19")):
            tool=self.fixture.bin/name
            tool.write_text("#!/bin/sh\n"+body+"\n")
            tool.chmod(0o755)
        self.run_entry("background","promote",*self.target[1:],success=False)
        self.run_entry("background","internal",success=False)
        self.assertFalse(self.fixture.observed())
        self.assertFalse((self.fixture.state/"beta/prepare-run.json").exists())

    @unittest.skipUnless(os.environ.get("REDUCTION_TEST_USER_SYSTEMD")=="1","opt in on a release host with a user manager")
    def test_detached_real_user_service_reattaches_to_same_stage(self):
        # A transient service starts with its manager environment. Pin the fixture home and tools in its checkout.
        allowed=("HOME","PATH","FIXTURE_CALLS","FIXTURE_PUBLIC","FIXTURE_SEAL","FIXTURE_CONTROL",
                 "REDUCTION_UPDATE_ROUTE_HELPER","REDUCTION_UPDATE_ROUTE_CONFIG_SHA256","REDUCTION_WINDOWS_JAVA_HOME")
        (self.root/"dev/build/env.sh").write_text("\n".join("export "+k+"="+shlex.quote(self.env[k]) for k in allowed)+"\n")
        self.env.update(XDG_RUNTIME_DIR=f"/run/user/{os.getuid()}",DBUS_SESSION_BUS_ADDRESS=f"unix:path=/run/user/{os.getuid()}/bus")
        launched=self.run_entry("background",*self.target)
        unit=launched.stdout.strip().split()[-1]
        self.assertTrue(unit.startswith("reduction-stage-prepare-") and unit.endswith(".service"))
        self.addCleanup(lambda:(self.control/"next").write_text("interrupt") if not (self.control/"next").exists() else None)
        self.wait_until((self.control/"started.json").is_file)
        before=self.status()
        self.assertEqual(before["unit"],unit)
        self.assertEqual(self.run_entry("background",*self.target).stdout.strip(),"background: existing "+unit)
        self.assertEqual(self.status()["workerPid"],before["workerPid"])
        # Stop only the transient service whose exact checkout, name and worker we just inspected.
        def service_property(name):
            return subprocess.run(["systemctl","--user","show",unit,"-p",name,"--value"],
                                  env=self.env,capture_output=True,text=True).stdout.strip()
        self.assertEqual(service_property("WorkingDirectory"),str(self.root))
        self.assertEqual(service_property("KillMode"),"control-group")
        subprocess.run(["systemctl","--user","stop",unit],env=self.env,check=True,timeout=12)
        self.wait_until(lambda:not self.status()["workerRunning"])
        self.wait_until(lambda:service_property("LoadState") in ("not-found",""))
        (self.control/"started.json").unlink()
        self.run_entry("background",*self.target)
        self.wait_until((self.control/"started.json").is_file)
        resumed=self.status()
        self.assertNotEqual(resumed["runId"],before["runId"])
        self.assertEqual(resumed["firstRunId"],before["runId"])
        (self.control/"next").write_text("continue")
        self.wait_until(lambda:self.status()["outcome"]=="prepared")
        self.assertEqual(self.status()["exitCode"],0)

