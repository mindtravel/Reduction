"""Verify profile paths through the Linux launcher and both legacy CARD reader entry points."""
import importlib
import json
import os
from pathlib import Path
import subprocess
import sys
import shutil
from uuid import uuid4
from tempfile import TemporaryDirectory
from unittest.mock import patch

ROOT = next(parent for parent in Path(__file__).resolve().parents if (parent / 'settings.gradle.kts').is_file())
NAMES = ("REDUCTION_CONFIG_DIR", "REDUCTION_DATA_DIR", "REDUCTION_TOOLS_DIR", "REDUCTION_AUDIO_DIR", "REDUCTION_CARD_READERS_DIR")
with TemporaryDirectory() as tmp:
    base = Path(tmp)
    bin_dir = base / "bin"
    bin_dir.mkdir()
    systemctl = bin_dir / "systemctl"
    systemctl.write_text('#!/bin/sh\nprintf "%s\\n" "$*" >> "$TRACE"\n')
    systemctl.chmod(0o755)
    env = {k: v for k, v in os.environ.items() if k not in NAMES}
    env.update(HOME=str(base), XDG_CONFIG_HOME=str(base / "unit-config"), TRACE=str(base / "calls"), PATH=str(bin_dir)+os.pathsep+env["PATH"])
    data = base / "profile data"
    tools = base / 'tools "version" 100%'
    def start(**paths):
        subprocess.run(["bash", str(ROOT / "platform/windows/start.sh"), "start"], check=True, env=env | paths)
    start(REDUCTION_DATA_DIR=str(data), REDUCTION_TOOLS_DIR=str(tools))
    conf = base / "unit-config/systemd/user/reduction-desktop.service.d"
    saved = (conf / "50-REDUCTION_TOOLS_DIR.conf").read_text()
    assert r'tools \"version\" 100%%' in saved, saved
    if "--systemd" in sys.argv:
        # Load the generated drop-ins into a uniquely named, runtime-only unit.
        # The real desktop service and its binding aren't modified by this test.
        runtime_units = Path(os.environ["XDG_RUNTIME_DIR"]) / "systemd/user"
        runtime_units.mkdir(parents=True,exist_ok=True)
        name = "reduction-profile-check-" + uuid4().hex + ".service"
        unit = runtime_units / name
        dropins = runtime_units / (name + ".d")
        probe = base / "observe.py"
        result = base / "service-observation.json"
        probe.write_text("import json,os,sys\nwith open(sys.argv[1],'w') as out: json.dump([os.environ.get('REDUCTION_DATA_DIR'),os.environ.get('REDUCTION_TOOLS_DIR')],out)\n")
        try:
            unit.write_text("\n".join(["[Unit]", "Description=Reduction profile fixture", "[Service]", "Type=oneshot",
                f'ExecStart=/usr/bin/python3 "{probe}" "{result}"', ""]))
            shutil.copytree(conf,dropins)
            subprocess.run(["systemctl","--user","daemon-reload"],check=True)
            subprocess.run(["systemctl","--user","start",name],check=True,timeout=30)
            assert json.loads(result.read_text()) == [str(data),str(tools)]
            print("PASS real systemd user service received both generated directory bindings exactly")
        finally:
            if unit.is_file(): unit.unlink()
            if dropins.is_dir():
                for entry in dropins.iterdir(): entry.unlink()
                dropins.rmdir()
            subprocess.run(["systemctl","--user","daemon-reload"],check=True)
    start()
    assert (conf / "50-REDUCTION_TOOLS_DIR.conf").read_text() == saved
    start(REDUCTION_TOOLS_DIR="")
    assert 'Environment="REDUCTION_TOOLS_DIR="' in (conf / "50-REDUCTION_TOOLS_DIR.conf").read_text()
    assert str(data) in (conf / "50-REDUCTION_DATA_DIR.conf").read_text()
    assert (base / "calls").read_text().count("daemon-reload") == 2
    overlap = base / "overlap"
    bad = subprocess.run(["bash",str(ROOT/"platform/windows/start.sh"),"--serve"],env=env | {
        "REDUCTION_DATA_DIR":str(overlap), "REDUCTION_CONFIG_DIR":str(overlap/"config")
    },capture_output=True,text=True,timeout=5)
    assert bad.returncode == 2 and "separate directories" in bad.stderr and not overlap.exists()
    print("PASS overlapping profile rejected before creating any logs")
    print("PASS Linux service retains per-profile path overrides and updates only explicitly changed paths")

    sys.path.insert(0, str(ROOT / "platform/windows/card"))
    sys.dont_write_bytecode = True
    reader = importlib.import_module("files")
    legacy = data / "card-readers"
    legacy.mkdir(parents=True)
    installed = base / ".local/lib/reduction/card-readers"
    with patch.dict(os.environ,env | {"REDUCTION_DATA_DIR":str(data)},clear=True):
        assert reader.reader_directory() == legacy
        installed.mkdir(parents=True)
        assert reader.reader_directory() == installed
        with patch.dict(os.environ,{"REDUCTION_TOOLS_DIR":str(tools)}):
            assert reader.reader_directory() == tools / "card-readers"
            explicit = base / "per-tool"
            with patch.dict(os.environ,{"REDUCTION_CARD_READERS_DIR":str(explicit)}):
                with patch.object(reader,"run",return_value=b"fixture") as catdoc:
                    assert reader.read_file(base/"input.doc",{"name":"input.doc"}) == "fixture"
                    assert str(explicit/"usr/bin/catdoc") in catdoc.call_args.args[0]
                package = explicit / "usr/lib/python3/dist-packages/xlrd"
                package.mkdir(parents=True)
                (package/"__init__.py").write_text("from contextlib import nullcontext\nfrom types import SimpleNamespace\ndef open_workbook(*args,**kwargs):\n return nullcontext(SimpleNamespace(sheets=lambda: []))\n")
                assert reader.read_file(base/"input.xls",{"name":"input.xls"}) == []
                assert Path(sys.modules["xlrd"].__file__).parent == package
    print("PASS DOC and XLS use the selected reader installation; old packages resolve only under their own profile")


if "--serve" in sys.argv:
    # Give the stock port its own loopback namespace so an existing desktop stays live.
    with TemporaryDirectory(dir="/var/tmp", prefix="reduction-log-serve-") as tmp:
        base=Path(tmp)
        program=base/"program"
        desktop=program/"device/windows"
        (desktop/"build/install").mkdir(parents=True)
        (program/"dev/build").mkdir(parents=True)
        shutil.copy2(ROOT/"platform/windows/start.sh",desktop/"start.sh")
        shutil.copy2(ROOT/"dev/build/env.sh",program/"dev/build/env.sh")
        (desktop/"build/install/reduction").symlink_to(ROOT/"platform/windows/build/install/reduction",target_is_directory=True)
        data=base/"data"
        data.mkdir()
        legacy=data/"desktop.log"
        legacy.write_text("fixture line before layout upgrade\n")
        script="""set -eu
"$1" --serve &
for _ in $(seq 1 500); do
  if curl -fsS --noproxy '*' --max-time 1 http://127.0.0.1:8780/index.html 2>/dev/null | grep -q settingsSheet; then
    exit 0
  fi
  sleep 0.1
done
exit 1"""
        subprocess.run(["bwrap","--die-with-parent","--unshare-user","--unshare-pid","--unshare-net",
                        "--ro-bind","/","/","--proc","/proc","--dev","/dev","--tmpfs","/tmp",
                        "--bind",str(base),str(base),"bash","-c",script,"probe",str(desktop/"start.sh")],
                       check=True,timeout=65,env=os.environ | {"HOME":str(base),"REDUCTION_DATA_DIR":str(data),
                       "REDUCTION_CONFIG_DIR":str(base/"config"),"REDUCTION_AUDIO_DIR":str(base/"audio"),
                       "PULSE_SERVER":"unix:/nonexistent","DEEPSEEK_API_KEY":""})
        log=(data/"logs/desktop.log").read_text()
        assert log.startswith("fixture line before layout upgrade\n") and "Reduction 已启动" in log
        assert not legacy.exists()
        print("PASS real Linux launcher and JVM preserved legacy log content and served the page on an isolated loopback")

