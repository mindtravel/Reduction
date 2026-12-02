"""Materialize the synthetic four-quadrant result and obtain its status from the packaged Staff reader."""
import base64
import hashlib
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile
import zipfile
import zlib


def quadrant_png():
    size = 256
    palette = ((255, 0, 0), (0, 255, 0), (0, 0, 255), (255, 255, 0))
    rows = b"".join(b"\x00" + b"".join(bytes(palette[(y >= size // 2) * 2 + (x >= size // 2)])
                                              for x in range(size)) for y in range(size))
    def chunk(name, data):
        return struct.pack(">I", len(data)) + name + data + struct.pack(">I", zlib.crc32(name + data))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">2I5B", size, size, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))


def picture_status(stage, classpath, sources, child):
    resource = "harness/run-agent.sh"
    expected = sources["plugin/harness/legacy/node/resources/" + resource]
    scripts = []
    for row in classpath:
        if row["distribution"]:
            with zipfile.ZipFile(child(stage, row["path"])) as jar:
                if resource in jar.namelist():
                    scripts.append(jar.read(resource))
    if len(scripts) != 1 or hashlib.sha256(scripts[0]).hexdigest() != expected:
        raise ValueError("Expected the same single packaged Staff status reader as the source manifest")
    image = quadrant_png()
    with tempfile.TemporaryDirectory(prefix="receipt-") as temp:
        home = Path(temp).resolve()
        workspace = home / "reduction-agents/picture"
        run = home / ".local/share/reduction-agents/reduction-agents_picture/runs/native-picture"
        result = run / "result"
        workspace.mkdir(parents=True)
        result.mkdir(parents=True)
        (result / "flag.png").write_bytes(image)
        (run / "exit").write_text("0\n", encoding="ascii")
        (run / "outputs").write_bytes(b"result/flag.png\n")
        reader = home / "status.sh"
        reader.write_bytes(re.sub(br"\r+\n", b"\n", scripts[0]))
        # Only the model-test process receives the live credential.
        env = {k: v for k, v in os.environ.items() if k not in ("DEEPSEEK_API_KEY", "REDUCTION_TEST_DEEPSEEK_AUTH_FILE")}
        if os.name == "nt":
            wsl = os.environ.get("REDUCTION_TEST_WSL") or shutil.which("wsl")
            if not wsl:
                raise ValueError("WSL is required to run the packaged Staff status reader")
            local = subprocess.check_output([wsl, "--exec", "wslpath", "-a", "-u", str(home)], text=True).strip()
            command = [wsl, "--exec", "env", "HOME=" + local, "sh", local + "/status.sh", "status",
                       local + "/reduction-agents/picture", "native-picture"]
        else:
            env["HOME"] = str(home)
            command = ["sh", str(reader), "status", str(workspace), "native-picture"]
        status = subprocess.check_output(command, env=env, timeout=30)
    image_hash = hashlib.sha256(image).hexdigest()
    header = b"=====IMAGE flag.png image/png=====\n"
    if (not status.startswith(b"STATE done 0\n") or (b"ARTIFACT " + image_hash.encode() + b" result/flag.png") not in status
            or status.count(header) != 1 or base64.b64decode(status.split(header)[1], validate=True) != image):
        raise ValueError("Packaged Staff status did not return the declared image and matching artifact receipt")
    name = "picture/status.txt"
    target = child(stage, name)
    target.parent.mkdir(parents=True)
    target.write_bytes(status)
    target.with_name("flag.png").write_bytes(image)
    return {"path": name, "imagePath": "picture/flag.png", "sha256": hashlib.sha256(status).hexdigest(), "imageSha256": image_hash,
            "producer": resource, "producerSha256": expected}
