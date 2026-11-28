"""Replay canonical mono 16 kHz PCM WAV files through an isolated desktop capture/v2 service."""
import argparse
import json
import queue
import threading
import urllib.request
import uuid
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("port", type=int)
parser.add_argument("wav", nargs="+", type=Path)
args = parser.parse_args()
base = f"http://127.0.0.1:{args.port}"
events = queue.Queue()
connection = urllib.request.urlopen(base + "/events", timeout=120)


def listen():
    for line in connection:
        if line.startswith(b"data: {"):
            events.put(json.loads(line[6:]))


def request(path, payload, *, method="POST", audio=False, headers=None):
    data = payload if audio else json.dumps(payload).encode()
    fields = {"X-Reduction": "1", "Content-Type": "audio/wav" if audio else "application/json"}
    fields.update(headers or {})
    req = urllib.request.Request(base + path, data=data, method=method, headers=fields)
    with urllib.request.urlopen(req, timeout=4) as response:
        return json.load(response)


def bridge(method, *values):
    return request("/bridge/" + method, list(values))


threading.Thread(target=listen, daemon=True).start()
for wav in args.wav:
    data = wav.read_bytes()
    capture = str(uuid.uuid4())
    owner = request("/capture/v2/owners", {"protocol": 2, "ownerId": str(uuid.uuid4()), "kind": "Page"})
    sequence = 0

    def command(action, **fields):
        global sequence
        sequence += 1
        return request("/capture/v2/commands", {
            "ownerId": owner["ownerId"], "epoch": owner["epoch"], "token": owner["token"],
            "commandId": str(uuid.uuid4()), "sequence": sequence, "action": action, **fields,
        })

    try:
        command("Begin", captureId=capture, source="BrowserStream", purpose="Chat")
        prepared = command("PrepareSend", captureId=capture, resourceStopped=True)["capture"]
        request("/capture/v2/audio/" + prepared["ticket"], data, method="PUT", audio=True, headers={
            "X-Capture-Owner": owner["ownerId"], "X-Capture-Epoch": owner["epoch"], "X-Capture-Token": owner["token"],
        })
        submission = command("CommitSend", captureId=capture)["capture"]["submissionId"]
    finally:
        command("CloseOwner")
    while True:
        evt = events.get(timeout=90)
        values = evt.get("args", [])
        if evt.get("signal") == "audioEnd":
            request("/audio-done?session=" + str(evt["session"]), {})
        if not values or values[0] not in (capture, submission):
            continue
        name = evt["fn"]
        if name == "onCaptureText":
            if values[0] != capture or values[1] != submission:
                raise RuntimeError("Capture text belongs to another submission")
            if bridge("submitVoice", submission, values[2], "[]").get("result") is not True:
                raise RuntimeError("The conversation rejected the capture submission")
        elif name in ("onAsrResult", "onTtsDone", "onChatError", "onTtsError"):
            print(submission, name, flush=True)
            break