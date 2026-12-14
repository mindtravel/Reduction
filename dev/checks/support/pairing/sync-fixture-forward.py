"""Direct loopback SSH test fixture for a temporary Android emulator and desktop."""
import json
import os
from pathlib import Path
import shlex
import sqlite3
import sys
import urllib.request
import urllib.error

prefix = ["curl", "-s", "-m", "60", "--noproxy", "*", "-H", "X-Reduction: 1"]
json_body = ["-H", "Content-Type: application/json", "--data-binary", "@-"]
routes = {tuple([*prefix, *(opts), "http://127.0.0.1:8780/personal/" + path]): path
          for path, opts in [("health", []), ("pair", json_body), ("join", json_body), ("exchange", json_body), ("parts", json_body)]}
args = tuple(shlex.split(os.environ.get("SSH_ORIGINAL_COMMAND", "")))
folder = Path(sys.argv[1])
control_command=tuple([*prefix,*json_body,"http://127.0.0.1:8780/control/exchange"])
routes[control_command]="control"
if args not in routes or (folder / "offline").exists():
    sys.exit(1)
route = routes[args]

def stage(result, **fields):
    if not (folder / "trace-sync-stages").is_file():
        return
    # Record boundary names only; pairing keys and sealed packet contents never enter this trace.
    with (folder / "sync-stages.jsonl").open("a") as trace:
        trace.write(json.dumps({"route": route, "result": result, **fields}) + "\n")

stage("arrived")
if route == "pair" and (folder/"require-invitation").exists():
    sys.exit(1)
body = None if route == "health" else sys.stdin.buffer.read()
if route in ("exchange", "control", "join", "parts"):
    packet = json.loads(body)
    expected = {"control":"workspace-control-sealed-v1","exchange":"personal-catalog-v1","parts":"personal-original-v1","join":"personal-invitation-v1"}[route]
    assert set(packet) == {"protocol", "sequence", "nonce", "body"} and packet["protocol"] == expected
target="/control/exchange" if route == "control" else "/personal/"+route
# These cut points operate on this fixture's local desktop facts. The SSH relay
# never gets the control key and never inspects plaintext inside a control packet.
def pending_deliveries():
    db = folder / "data" / "workspace-chiefs" / "tickets.sqlite3"
    with sqlite3.connect(db.as_uri()+"?mode=ro",uri=True) as con:
        return con.execute("SELECT count(*) FROM chief_notification_delivery d JOIN chief_notification_subscription s ON s.id=d.subscription WHERE s.source LIKE 'phone/%' AND d.acknowledged=0").fetchone()[0]

def has_question():
    query = urllib.request.Request(f"http://127.0.0.1:{int(sys.argv[2])}/chief/questions",data=b"{}",headers={"X-Reduction":"1","Content-Type":"application/json"})
    with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(query,timeout=8) as result:
        return any(q.get("subject")=="mention" and q.get("text")=="需要哪份样本？" for q in json.load(result))

if route=="control" and (folder/"lose-question-ack").is_file() and (folder/"question-reply-lost").is_file():
    sys.exit(1)
had_pending = route=="control" and not (folder/"dot-only").is_file() and pending_deliveries()>0
watch_question = route=="control" and (folder/"lose-question-ack").is_file() and not (folder/"question-reply-lost").exists()
def received_sequence():
    db = folder / "data" / "personal.sqlite3"
    with sqlite3.connect(db.as_uri()+"?mode=ro",uri=True) as con:
        return con.execute("SELECT body FROM content_parts WHERE kind='device' AND id='sync.received' AND part=0").fetchone()

def cut_target_committed():
    marker = folder / "cut-card.json"
    if not marker.is_file():
        return True
    target = json.loads(marker.read_text())
    with sqlite3.connect((folder / "data" / "personal.sqlite3").as_uri()+"?mode=ro",uri=True) as con:
        row = con.execute("SELECT a.hash FROM card_names c JOIN attachments a ON a.owner_kind=\'card\' AND a.owner_id=c.id WHERE c.title=? AND a.id=?", (target["title"],target["attachment"])).fetchone()
        return row == (target["hash"],)

cut_on_commit = route == "exchange" and (folder / "drop-once").is_file()
capture_commit = route == "exchange" and (folder / "capture-before-delete").is_file()
previous_sequence = received_sequence() if cut_on_commit or capture_commit else None
had_question = watch_question and has_question()
req = urllib.request.Request(f"http://127.0.0.1:{int(sys.argv[2])}"+target, data=body,
                             headers={"X-Reduction": "1", "Content-Type": "application/json"})
http = urllib.request.build_opener(urllib.request.ProxyHandler({}))
try:
    with http.open(req, timeout=60) as response:
        answer = response.read()
except urllib.error.HTTPError as error:
    stage("http-" + str(error.code))
    raise
if cut_on_commit or capture_commit:
    current_sequence = received_sequence()
    committed = previous_sequence != current_sequence
    stage("ack", before=previous_sequence and previous_sequence[0], after=current_sequence and current_sequence[0])
else:
    committed = False
    stage("ack", responseBytes=len(answer), resumed=(folder / "resumed").is_file())
if capture_commit and committed:
    try:
        with (folder/"predelete-envelope.json").open("xb") as capture:
            capture.write(body)
    except FileExistsError:
        pass
if route=="control" and had_pending and pending_deliveries()==0:
    (folder/"delivery-acknowledged").touch()
    if (folder/"lose-committed-ack-once").is_file():
        (folder/"lose-committed-ack-once").rename(folder/"committed-ack-reply-lost")
        sys.exit(1)
if watch_question and not had_question and has_question():
    (folder/"question-reply-lost").touch()
    sys.exit(1)
if route == "exchange" and (not cut_on_commit or (committed and cut_target_committed())):
    with (folder / "events.jsonl").open("a") as trace:
        trace.write(json.dumps({"length": len(body), "resumed": (folder / "resumed").is_file()}) + "\n")
    if cut_on_commit:
        stage("committed-reply-dropped", before=previous_sequence and previous_sequence[0], after=current_sequence[0])
        (folder / "drop-once").rename(folder / "offline")
        sys.exit(1)
sys.stdout.buffer.write(answer)
