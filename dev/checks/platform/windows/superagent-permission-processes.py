"""Test-only Linux host PID/start-time and pidfd observer; no namespace-local PID assumptions."""
import json
import os
import re
import select
import signal
import sys
import time

main, prefix = int(sys.argv[1]), sys.argv[2]
known, fds, buffer = {}, {}, b""

def send(value):
    value["atNs"] = str(time.monotonic_ns())
    print(json.dumps(value), flush=True)

def inventory():
    rows = {}
    for item in os.listdir("/proc"):
        if not item.isdigit():
            continue
        pid = int(item)
        try:
            with open("/proc/" + item + "/stat") as stream:
                raw = stream.read()
            end = raw.rfind(")")
            fields = raw[end + 2:].split()
            with open("/proc/" + item + "/cmdline", "rb") as stream:
                command = stream.read().replace(b"\0", b" ").decode(errors="replace")
            rows[pid] = dict(pid=pid, ppid=int(fields[1]), start=fields[19], state=fields[0],
                             commandName=raw[raw.find("(") + 1:end], command=command)
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            pass
    return rows

def scan():
    rows, tags = inventory(), {}
    for pid, row in rows.items():
        if pid in (os.getpid(), main):
            continue
        match = re.search(re.escape(prefix) + r"_([ab])", row["command"])
        if not match:
            continue
        tag = match.group(1)
        tags[pid] = tag
        chain, seen, parent = [], set(), row["ppid"]
        while parent in rows and parent not in (main, 0, 1, os.getpid()) and parent not in seen:
            seen.add(parent)
            chain.append(parent)
            parent = rows[parent]["ppid"]
        if parent == main:
            for value in chain:
                tags[value] = tag
    changed = True
    while changed:
        changed = False
        for pid, row in rows.items():
            if pid not in tags and row["ppid"] in tags:
                tags[pid] = tags[row["ppid"]]
                changed = True
    for pid, tag in tags.items():
        row = rows[pid]
        identity = str(pid) + ":" + row["start"]
        if identity in known or row["state"] in ("Z", "X"):
            continue
        try:
            fd = os.pidfd_open(pid)
        except ProcessLookupError:
            continue
        record = {key: row[key] for key in ("pid", "ppid", "start", "state", "commandName")}
        record.update(identity=identity, tag=tag, foundNs=str(time.monotonic_ns()), exitNs=None)
        known[identity], fds[fd] = record, identity
        send(dict(kind="found", process=record))
    for record in known.values():
        row = rows.get(record["pid"])
        record["alive"] = bool(row and row["start"] == record["start"] and row["state"] not in ("Z", "X"))

def exited(fd):
    record = known[fds.pop(fd)]
    os.close(fd)
    record["exitNs"], record["alive"] = str(time.monotonic_ns()), False
    send(dict(kind="exit", process=record))

send(dict(kind="ready", pid=os.getpid(), mainPid=main))
while True:
    scan()
    readable, _, _ = select.select([0] + list(fds), [], [], .01)
    for fd in readable:
        if fd:
            exited(fd)
    if 0 not in readable:
        continue
    data = os.read(0, 65536)
    if not data:
        break
    buffer += data
    while b"\n" in buffer:
        raw, buffer = buffer.split(b"\n", 1)
        request = json.loads(raw)
        scan()
        for fd in select.select(list(fds), [], [], 0)[0]:
            exited(fd)
        if request["action"] == "kill-owned":
            for fd in list(fds):
                try:
                    signal.pidfd_send_signal(fd, signal.SIGKILL)
                except ProcessLookupError:
                    pass
        send(dict(kind="reply", id=request["id"], processes=list(known.values())))
for fd in fds:
    os.close(fd)
