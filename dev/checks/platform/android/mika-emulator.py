#!/usr/bin/env python3
"""Replay the Mika UI checks on the prepared, test-only Linux/WSL emulator profile."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import socket
import subprocess
import sys
import time
import uuid
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
QA = "com.mindtravel.reduction.mikaqa"
MIKA = "com.wangzan101.mika"
DEBUG = "com.mindtravel.deepseekassistant.debug"

def save(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False), encoding="utf-8")

def listening(port):
    with socket.socket() as sock:
        sock.settimeout(1)
        return sock.connect_ex(("127.0.0.1", port)) == 0

def listener_pid(port):
    output = subprocess.check_output(["ss", "-H", "-lntp", f"sport = :{port}"], text=True)
    pids = set(re.findall(r"pid=(\d+)", output))
    if len(pids) != 1:
        raise RuntimeError(f"Port {port} has no unique observable owner")
    return int(pids.pop())

def checksum(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()

class Lab:
    def __init__(self, config):
        self.c = config
        self.root = Path(config["profile"]).resolve()
        self.sdk = Path(config["sdk"]).resolve()
        self.adb_port = int(config["adbPort"])
        self.console = int(config["consolePort"])
        self.model_port = int(config["modelPort"])
        self.serial = "emulator-" + str(self.console)
        # This verifier only owns one explicitly prepared AVD. Fail closed on a substituted profile.
        if not self.root.is_relative_to(Path.home() / ".local/share/reduction-devices") or config["avd"] != "ReductionMikaQA":
            raise ValueError("Expected the prepared ReductionMikaQA test profile")
        if set(config["packages"]) != {QA, MIKA, DEBUG}:
            raise ValueError("Unexpected APK identity in test configuration")
        if not (self.root / "avds/ReductionMikaQA.avd/config.ini").is_file():
            raise FileNotFoundError("The selected test AVD has not been prepared")
        self.env = os.environ | {
            "HOME": str(self.root / "home"), "ANDROID_HOME": str(self.sdk),
            "ANDROID_USER_HOME": str(self.root / "android-user"), "ANDROID_EMULATOR_HOME": str(self.root / "emulator"),
            "ANDROID_AVD_HOME": str(self.root / "avds"), "ANDROID_ADB_SERVER_PORT": str(self.adb_port),
            "ANDROID_SERIAL": self.serial, "XDG_RUNTIME_DIR": str(self.root / "run"), "TMPDIR": str(self.root / "tmp"),
            "PATH": str(self.sdk / "platform-tools") + ":" + os.environ["PATH"],
            "REDUCTION_MIKA_CLI": str(self.root / "mika-selected"),
            "REDUCTION_CONFIG_DIR": str(self.root / "reduction-host/config"),
            "REDUCTION_DATA_DIR": str(self.root / "reduction-host/data"),
        }
        # No inherited network pairing is permitted to override this test device.
        for key in ("REDUCTION_MIKA_URL", "REDUCTION_MIKA_TOKEN_FILE", "ADB_SERVER_SOCKET"):
            self.env.pop(key, None)

    def command(self, args, *, input=b"", timeout=60):
        result = subprocess.run(args, input=input, capture_output=True, env=self.env, timeout=timeout)
        if result.returncode:
            raise RuntimeError(f"{Path(args[0]).name} exited {result.returncode}: {result.stderr.decode(errors='replace')[:200]}")
        return result.stdout

    def adb(self, *args, **kwargs):
        return self.command([str(self.sdk / "platform-tools/adb"), "-P", str(self.adb_port), "-s", self.serial, *args], **kwargs)

    def shell(self, *args):
        return self.adb("shell", *args).decode(errors="replace").strip()

    def check_adb_server(self):
        if not listening(self.adb_port):
            return
        process = Path("/proc") / str(listener_pid(self.adb_port))
        if (process / "exe").resolve() != (self.sdk / "platform-tools/adb").resolve():
            raise RuntimeError("Private ADB port belongs to another executable")
        environment = (process / "environ").read_bytes().split(b"\0")
        if b"ANDROID_USER_HOME=" + os.fsencode(self.root / "android-user") not in environment:
            raise RuntimeError("Private ADB server belongs to another user profile")

    def close_unused_adb(self):
        if listening(self.console) or not listening(self.adb_port):
            return
        self.check_adb_server()
        prefix = [str(self.sdk / "platform-tools/adb"), "-P", str(self.adb_port)]
        devices = self.command(prefix + ["devices"]).decode().splitlines()[1:]
        if any(row.strip() for row in devices):
            return
        self.command(prefix + ["kill-server"])

    def assert_device(self):
        # Also verify the actual emulator's profile; a device name alone can collide.
        self.assert_emulator_owner()
        self.check_adb_server()
        named = self.adb("emu", "avd", "name").decode().splitlines()
        if not named or named[0] != self.c["avd"] or self.shell("getprop", "ro.kernel.qemu") != "1":
            raise RuntimeError("The selected serial did not identify the owned test AVD")

    def assert_emulator_owner(self):
        matches = []
        for proc in Path("/proc").glob("[0-9]*"):
            try:
                cmd = (proc/"cmdline").read_bytes().split(b"\0")
                if not cmd or not cmd[0].startswith(os.fsencode(str(self.sdk/"emulator")+"/")): continue
                if cmd[cmd.index(b"-port")+1] != str(self.console).encode() or cmd[cmd.index(b"-avd")+1] != self.c["avd"].encode(): continue
                env = (proc/"environ").read_bytes().split(b"\0")
                if b"ANDROID_AVD_HOME="+os.fsencode(self.root/"avds") in env: matches.append(proc.name)
            except (PermissionError, FileNotFoundError, ValueError): continue
        if len(matches)!=1: raise RuntimeError("Emulator ownership check failed: " + str(matches))

    def start_emulator(self):
        self.check_adb_server()
        if not listening(self.console):
            if listening(self.console+1): raise RuntimeError("Adjacent emulator port already in use")
            self.command([str(self.sdk/"platform-tools/adb"), "-P",str(self.adb_port),"start-server"])
            log=(self.root/"logs/replay-emulator.log").open("ab")
            args=[str(self.sdk/"emulator/emulator"),"-avd",self.c["avd"],"-port",str(self.console),"-no-window","-no-snapshot","-no-boot-anim","-no-audio","-gpu","swiftshader_indirect"]
            self.emulator=subprocess.Popen(args,stdout=log,stderr=log,stdin=subprocess.DEVNULL,env=self.env,start_new_session=True)
            log.close()
        for _ in range(90):
            try:
                self.assert_device()
                if self.shell("getprop","sys.boot_completed")=="1": return
            except (RuntimeError, IndexError, subprocess.TimeoutExpired): pass
            if getattr(self,"emulator",None) and self.emulator.poll() is not None: raise RuntimeError("Owned emulator exited before boot")
            time.sleep(2)
        raise RuntimeError("Test emulator did not boot")

    def verify_packages(self, *, install_missing=False):
        records={}
        for package, meta in self.c["packages"].items():
            path=Path(meta["apk"])
            if checksum(path)!=meta["sha256"]: raise RuntimeError("APK file changed: "+package)
            present = "package:" + package in self.shell("cmd", "package", "list", "packages", package).splitlines()
            if not present:
                if not install_missing:
                    raise RuntimeError("Missing test APK: " + package)
                self.adb("install","--no-streaming",str(path),timeout=150)
            installed=self.shell("pm","path",package).splitlines()
            if len(installed)!=1 or not installed[0].startswith("package:"): raise RuntimeError("Unexpected installed package: "+package)
            installed_sha=self.shell("sha256sum",installed[0][8:]).split()[0]
            if installed_sha!=meta["sha256"]: raise RuntimeError("Installed APK digest differs: "+package)
            records[package]=installed_sha
        return records

    def configure(self):
        self.assert_device()
        self.shell("wm","dismiss-keyguard")
        self.adb("reverse",f"tcp:{self.model_port}",f"tcp:{self.model_port}")
        self.launch(MIKA)
        cli=Path(self.c["officialCli"])
        reply=json.loads(self.command([str(cli),"--device",self.serial,"--json","connect"]))
        if not reply.get("connected") or reply.get("device")!=self.serial: raise RuntimeError("Mika failed to pair to selected emulator")
        # Host always invokes the official CLI with this explicit serial.
        import shlex
        wrapper=self.root/"mika-selected"
        wrapper.write_text("#!/bin/sh\nexec "+shlex.quote(str(cli))+" --device "+shlex.quote(self.serial)+' "$@"\n')
        wrapper.chmod(0o700)
        if not self.toggle(True): raise RuntimeError("Mika is unavailable in this Reduction distribution")
        self.shell("input","keyevent","3")
        return {k:reply[k] for k in ("device","connected","transport","api_version","server_version") if k in reply}

    def host(self, tool, args=None, enabled=None):
        req={"tool":tool,"args":args or {}}
        if enabled is not None: req["enabled"]=enabled
        lib=self.root/"distribution/lib"
        cp=str(self.root/"probe-classes")+":"+str(lib/"*")
        output=self.command([str(Path(self.c["jdk"])/"bin/java"),"-cp",cp,"com.mindtravel.reduction.desktop.MikaEmulatorProbeKt"], input=json.dumps(req).encode(),timeout=75)
        return json.loads(output)

    def toggle(self, enabled):
        return self.host("set-enabled", enabled=enabled)["permitted"]

    def launch(self, package):
        component=self.shell("cmd","package","resolve-activity","--brief","-a","android.intent.action.MAIN","-c","android.intent.category.LAUNCHER",package).splitlines()[-1]
        if not component.startswith(package+"/"): raise RuntimeError("Missing launcher: "+package)
        self.shell("am","start","-W","-n",component)

    def screenshot(self,path):
        data=self.adb("exec-out","screencap","-p")
        if not data.startswith(b"\x89PNG"): raise RuntimeError("Device screenshot failed")
        path.write_bytes(data)

    def activities(self):
        result={}
        display=None
        for line in self.shell("dumpsys","activity","activities").splitlines():
            m=re.match(r"Display #(\d+)",line)
            if m: display=m[1]
            if "topResumedActivity=" in line:
                m=re.search(r"\bu\d+ ([^ ]+/[^ ]+) t\d+",line)
                if m and display is not None:result[display]=m[1]
        return result

    def task(self,label,goal,out):
        reply=self.host("mika_phone_task",{"goal":goal,"request_id":str(uuid.uuid4())})
        save(out/(label+"-submit.json"),reply)
        if reply["toolStatus"]!="SUCCEEDED": raise RuntimeError(label+" submission failed")
        return reply["receipt"]["task_id"]

    def wait(self,label,tid,out,timeout=480):
        deadline=time.monotonic()+timeout; observations=[]
        while time.monotonic()<deadline:
            reply=self.host("mika_phone_status",{"task_id":tid})
            item=reply["receipt"]
            if not isinstance(item,dict): raise RuntimeError("Mika status failed")
            point={"status":item.get("status"),"step":item.get("step"),"progress":item.get("progress"),"activities":self.activities()}
            if not observations or observations[-1]!=point:
                observations.append(point);save(out/(label+"-observations.json"),observations)
            if point["status"] not in ("queued","running","starting","accepted"):
                save(out/(label+"-final.json"),reply)
                return item
            time.sleep(3)
        raise TimeoutError(label+" did not reach a terminal state")

    def stop(self):
        self.assert_device()
        self.adb("emu","kill")
        for _ in range(45):
            if not listening(self.console):return
            time.sleep(1)
        raise RuntimeError("Emulator did not release its console port")


def start_model(lab, audit):
    token=lab.root/"planner/preview.token"
    if not token.is_file():raise RuntimeError("Prepare the isolated provider and pair it with the test AVD once")
    script=HERE/"mika-codex.py"
    started=None
    if not listening(lab.model_port):
        log=(lab.root/"logs/replay-model.log").open("ab")
        cmd=[sys.executable,"-u",str(script),"--codex",lab.c["codex"],"--work-dir",lab.c["work"],"--token-file",str(token),"--audit",str(audit),"--phone-ui-only","--port",str(lab.model_port),"--model",lab.c["model"],"--timeout","150"]
        started=subprocess.Popen(cmd,stdout=log,stderr=log,stdin=subprocess.DEVNULL,start_new_session=True)
        log.close()
        for _ in range(80):
            if listening(lab.model_port):break
            if started.poll() is not None:raise RuntimeError("Local inference adapter failed to start")
            time.sleep(.1)
    # A listener from another lab must never receive this profile's pairing material.
    owners=[]
    for p in Path("/proc").glob("[0-9]*/cmdline"):
        try:
            a=p.read_bytes().split(b"\0")
            if os.fsencode(script) in a and os.fsencode(token) in a and a[a.index(b"--port")+1]==str(lab.model_port).encode():
                owners.append(int(p.parent.name))
        except (FileNotFoundError, PermissionError, ValueError, IndexError): pass
    if len(owners)!=1 or listener_pid(lab.model_port)!=owners[0]:raise RuntimeError("The model port does not belong to this test adapter")
    import urllib.request
    req=urllib.request.Request(f"http://127.0.0.1:{lab.model_port}/v1/models",headers={"Authorization":"Bearer "+token.read_text().strip()})
    with urllib.request.urlopen(req,timeout=5) as r: models=json.load(r)["data"]
    if not any(m.get("id")==lab.c["model"] for m in models): raise RuntimeError("Incorrect test provider")
    return started

def verify(lab, out):
    from xml.etree.ElementTree import fromstring
    installed=lab.verify_packages(install_missing=True)
    save(out/"installed-packages.json",installed)
    save(out/"pair.json",lab.configure())
    status=lab.host("mika_phone_status")
    save(out/"doctor.json",status)
    assert status["receipt"]["connection"]=="ok" and status["receipt"]["device_state"]["device"]["helper_available"]

    first=lab.task("open","Open QA Notes (com.mindtravel.reduction.mikaqa) and inspect it. Report the heading and save button labels without editing anything. Use phone UI tools only.",out)
    result=lab.wait("open",first,out)
    answer=result.get("answer","")
    assert result["status"]=="done" and "qa notes" in answer.lower() and "save note" in answer.lower()
    lab.launch(QA)
    lab.screenshot(out/"open-inspector.png")
    # The verifier releases the primary screen. Mika operates a different virtual display.
    lab.shell("input","keyevent","3")
    marker="MikaQA-"+uuid.uuid4().hex[:8].upper()
    second=lab.task("write","Open QA Notes (com.mindtravel.reduction.mikaqa). Tap Test note, type exactly "+marker+" and tap SAVE NOTE. Read back the complete Saved: label. Use the phone screen only.",out)
    result=lab.wait("write",second,out)
    assert result["status"]=="done" and marker in result.get("answer","")
    stored=fromstring(lab.adb("exec-out","run-as",QA,"cat","shared_prefs/NotesActivity.xml")).find("string[@name='saved_note']").text
    assert stored==marker
    lab.launch(QA)
    raw=lab.adb("exec-out","uiautomator","dump","/dev/tty")
    tree=fromstring(raw[raw.index(b"<?xml"):raw.index(b"</hierarchy>")+len(b"</hierarchy>")])
    labels=[n.get("text") for n in tree.iter("node") if n.get("text")]
    assert "Saved: "+marker in labels
    lab.screenshot(out/"saved-inspector.png")
    save(out/"persisted.json",{"expected":marker,"stored":stored,"reopenedLabels":labels})
    lab.shell("input","keyevent","3")
    third=lab.task("back","Open Android Settings. Open the Network & internet section without changing any settings. Then use Back to return to Settings’ own main page. Inspect the final page and report two other section labels visible there. Use the phone screen only, not the system Home key.",out)
    result=lab.wait("back",third,out)
    assert result["status"]=="done"
    labels=("apps","notifications","battery","storage","display","connected devices","security","wallpaper","accessibility","sound")
    if sum(s in result.get("answer","").lower() for s in labels)<2:
        raise RuntimeError("The returned Settings page did not verify two recognizable root entries")
    cancelled=lab.task("cancel","Ask me which draft to use and wait for my answer. Do not modify anything.",out)
    ack=lab.host("mika_phone_cancel",{"task_id":cancelled})
    assert ack["receipt"].get("accepted") is True
    save(out/"cancel-ack.json",ack)
    assert lab.wait("cancel",cancelled,out,timeout=60)["status"]=="cancelled"
    assert lab.toggle(False) is False
    try:
        denied=lab.host("mika_phone_status",{"task_id":third})
        assert denied["toolStatus"]=="FAILED" and denied["code"]=="unknown_tool"
        save(out/"revoked.json",denied)
    finally:
        assert lab.toggle(True) is True
    return third

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("action",choices=("status","run","stop"))
    p.add_argument("--config",type=Path, default=HERE/"mika-qa-local.json")
    args=p.parse_args()
    lab=Lab(json.loads(args.config.read_text()))
    if args.action=="status":
        if not listening(lab.console):
            print(json.dumps({"serial":lab.serial,"avd":lab.c["avd"],"running":False}));return
        lab.assert_device()
        print(json.dumps({"serial":lab.serial,"avd":lab.c["avd"],"packages":lab.verify_packages()}));return
    with (lab.root/"verification.lock").open("a") as guard:
        fcntl.flock(guard.fileno(),fcntl.LOCK_EX|fcntl.LOCK_NB)
        if args.action=="stop":
            if listening(lab.console):lab.stop()
            lab.close_unused_adb();return
        out=Path(lab.c["evidence"])/("run-"+time.strftime("%Y%m%d-%H%M%S")+"-"+uuid.uuid4().hex[:6])
        out.mkdir(parents=True)
        print("Evidence",out,flush=True)
        model=None
        try:
            model=start_model(lab,out/"model-audit.jsonl")
            lab.start_emulator()
            ticket=verify(lab,out)
            lab.stop()
            disconnected=lab.host("mika_phone_status",{"task_id":ticket})
            assert disconnected["toolStatus"]=="FAILED"
            save(out/"disconnected.json",disconnected)
            save(out/"result.json",{"passed":True,"serial":lab.serial,"lastTask":ticket,
                "verified":["device identity and installed APK digests","Mika app launch and observation","saved note, private test storage and UI readback","return to Settings main screen","cancellation","revocation","device offline"]})
            print("PASS",out,flush=True)
        except Exception as e:
            save(out/"result.json",{"passed":False,"error":str(e),"serial":lab.serial})
            raise
        finally:
            if getattr(lab,"emulator",None) is not None and lab.emulator.poll() is None:
                lab.stop()
            lab.close_unused_adb()
            if model is not None and model.poll() is None:
                import signal
                os.killpg(model.pid,signal.SIGTERM)
                model.wait(timeout=10)

if __name__=="__main__": main()
