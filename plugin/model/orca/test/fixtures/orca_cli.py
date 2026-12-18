#!/usr/bin/env python3
"""Fake Orca command line: answers the --json commands the Orca plugin uses, from a scenario file."""
import json
import os
import sys

DIR = os.path.dirname(os.path.abspath(__file__))
CONFIG = os.path.join(DIR, "scenario.json")
STATE = os.path.join(DIR, "state.json")
TRACE = os.path.join(DIR, "trace.jsonl")


def load(path, default):
    try:
        with open(path, encoding="utf-8") as source:
            return json.load(source)
    except Exception:
        return default


cfg = load(CONFIG, {})
# "sessions" in the scenario are agents the person opened in Orca themselves; "terminals" have not reported yet.
state = load(STATE, {"repos": cfg.get("repos", []), "sessions": dict(cfg.get("sessions", {})), "launches": 0, "requests": 0})
args = sys.argv[1:]
with open(TRACE, "a", encoding="utf-8") as out:
    out.write(json.dumps({"args": args, "cwd": os.getcwd()}, ensure_ascii=False) + "\n")


def save():
    with open(STATE + ".tmp", "w", encoding="utf-8") as out:
        json.dump(state, out, ensure_ascii=False)
    os.replace(STATE + ".tmp", STATE)


def ok(result):
    save()
    print(json.dumps({"id": "fixture", "ok": True, "result": result, "_meta": {}}, ensure_ascii=False))
    sys.exit(0)


def fail(code, message, data=None):
    save()
    print(json.dumps({"id": "fixture", "ok": False, "error": {"code": code, "message": message, "data": data or {}}}))
    sys.exit(1)


def flag(name):
    return args[args.index(name) + 1] if name in args else None


running = cfg.get("running", True)
command = " ".join(a for a in args[:2] if not a.startswith("-"))
if command != "status" and not running:
    fail("runtime_unavailable", "Orca is not running", {"nextSteps": ["orca open"]})


def new_session(agent, prompt, title):
    state["launches"] += 1
    sid = "sess-%d" % (len(state["sessions"]) + 1)
    selector = flag("--worktree") or ""
    state["sessions"][sid] = {"agent": agent, "title": title, "state": "working", "turn": 0, "step": 0,
                              "worktreeId": selector[3:] if selector.startswith("id:") else None,
                              "model": flag("--model"),
                              "entries": [{"kind": "message", "role": "user", "text": prompt}]}
    return sid


if command == "status":
    ok({"app": {"running": running, "pid": 7}, "runtime": {"state": "ready" if running else "unavailable",
                                                           "appVersion": "1.4.313"}})
elif command == "agent installed":
    ok({"agents": cfg.get("agents", [])})
elif command == "account list":
    ok(cfg.get("accounts", {}))
elif command == "agent models":
    agent = flag("--agent")
    listed = cfg.get("models", {})
    if agent not in listed:
        fail("capability_unsupported", "Agent %s does not support --model at launch." % agent)
    ok({"agent": agent, "origin": "probe", "models": listed[agent]})
elif command == "repo list":
    ok({"repos": state["repos"]})
elif command == "repo add":
    repo = {"id": "repo-%d" % (len(state["repos"]) + 1), "path": flag("--path"), "kind": flag("--kind")}
    state["repos"].append(repo)
    ok({"repo": repo})
elif command == "agent list":
    rows = [{"orcaSessionId": sid, "kind": s.get("kind", "chat"), "agent": s["agent"], "state": s["state"], "title": s["title"],
             "worktreeId": s.get("worktreeId"), "updatedAt": s.get("updatedAt", 1000),
             "lastAssistantMessage": next((e["text"] for e in reversed(s["entries"]) if e.get("role") == "assistant"), None)}
            for sid, s in state["sessions"].items()]
    rows += [dict(t, orcaSessionId=None) for t in cfg.get("terminals", [])]
    ok({"agents": rows})
elif command == "agent launch":
    selector = flag("--worktree") or ""
    if not any(selector == "id:%s::%s" % (r["id"], r["path"]) for r in state["repos"]):
        fail("selector_not_found", "No workspace matches " + selector)
    agent, prompt, retry = flag("--agent"), flag("--prompt"), flag("--retry-launch")
    mode = cfg.get("launch", "ok")
    if retry:
        if retry != "op-1" or state.get("retried"):
            fail("retry_refused", "unknown operation")
        state["retried"] = True
        sid = new_session(agent, prompt, prompt[:60])
        ok({"outcome": {"kind": "chat", "sessionId": sid}, "prompt": {"messageId": "m1"}, "operationId": "op-1"})
    if mode in ("unknown_started", "unknown_lost"):
        if mode == "unknown_started":
            new_session(agent, prompt, prompt[:60])
        else:
            state["launches"] += 1
        fail("agent_session_operation_unknown", "The launch reply was lost", {"operationId": "op-1", "retrySafe": True})
    sid = new_session(agent, prompt, prompt[:60])
    ok({"outcome": {"kind": "chat", "sessionId": sid}, "prompt": {"messageId": "m1"}, "operationId": "op-1"})
elif command == "agent read":
    sid = args[2].split(":", 1)[1]
    s = state["sessions"][sid]
    turns = cfg.get("turns", [])
    script = turns[s["turn"]] if s["turn"] < len(turns) else []
    if not s.get("halted") and s["step"] < len(script):
        step = script[s["step"]]
        s["step"] += 1
        if "add" in step:
            s["entries"].append(step["add"])
        if "finish" in step:
            s["entries"][-1]["state"] = step["finish"]
        if "state" in step:
            s["state"] = step["state"]
    limit = int(flag("--limit") or 20)
    ok({"orcaSessionId": sid, "kind": "chat", "agent": s["agent"], "entries": s["entries"][-limit:], "state": s["state"]})
elif command == "agent send":
    sid = flag("--id").split(":", 1)[1]
    if sid not in state["sessions"]:
        fail("session_not_found", "No agent has this Orca session ID")
    s = state["sessions"][sid]
    if s.get("kind", "chat") != "chat":
        fail("terminal_refused", "Terminal agents are refused")
    state["requests"] += 1
    s["entries"].append({"kind": "message", "role": "user", "text": flag("--text")})
    if "--now" in args:
        s["halted"] = True
        s["state"] = "done"
    else:
        s["turn"] += 1
        s["step"] = 0
        s["state"] = "working"
    ok({"receipt": {"requestId": "req-%d" % state["requests"]}})
else:
    fail("unknown_command", "fixture does not know " + " ".join(args))
