#!/usr/bin/env python3
"""Fake Codex App Server over stdio for isolated benchmark and protocol tests."""
import json
import os
import sys

DIR = os.path.dirname(os.path.abspath(__file__))
TRACE = os.path.join(DIR, "trace.jsonl")
STATE = os.path.join(DIR, "state.json")
CONFIG = os.path.join(DIR, "fixture_config.json")
PID = os.getpid()


def append_trace(value):
    with open(TRACE, "a", encoding="utf-8") as out:
        out.write(json.dumps(value, ensure_ascii=False) + "\n")
        out.flush()


def read_state():
    try:
        with open(STATE, encoding="utf-8") as source:
            return json.load(source)
    except Exception:
        return {"rounds": 0}


def write_state(value):
    with open(STATE + ".tmp", "w", encoding="utf-8") as out:
        json.dump(value, out)
    os.replace(STATE + ".tmp", STATE)


def read_config():
    try:
        with open(CONFIG, encoding="utf-8") as source:
            return json.load(source)
    except Exception:
        return {"turns": [], "final": "done"}


CONFIGURED = read_config()


def send(value):
    sys.stdout.write(json.dumps(value, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def result(request_id, value):
    send({"id": request_id, "result": value})


def notify(method, params):
    send({"method": method, "params": params})


def server_request(request_id, method, params):
    send({"id": request_id, "method": method, "params": params})


def main():
    append_trace({"event": "start", "pid": PID})
    state = read_state()
    round_number = state.get("rounds", 0) + 1
    saw_turn = False
    pending = None
    next_server_id = 1000
    active_thread = None
    active_turn = None
    dynamic_mode = False
    tool_calls_started = 0
    completed_turns = 0
    tool_queue = []
    turns_in_scenario = CONFIGURED.get("turns")
    final = CONFIGURED.get("final", "done")
    login_fail = CONFIGURED.get("login_fail", False)
    fail_after_calls = CONFIGURED.get("fail_after_calls")
    disconnect_after_calls = CONFIGURED.get("disconnect_after_calls")
    legacy_tools = CONFIGURED.get("legacyTools", len((turns_in_scenario or [[]])[0]))

    def persist_round():
        write_state({"rounds": round_number})

    def finish(answer):
        notify("item/completed", {"threadId": active_thread, "turnId": active_turn, "item": answer})
        notify("turn/completed", {"threadId": active_thread, "turn": {"id": active_turn, "status": "completed"}})

    def issue_next_tool():
        nonlocal pending, next_server_id, tool_calls_started
        tool, index = tool_queue.pop(0)
        tool_calls_started += 1
        call_id = "call-" + str(tool_calls_started)
        next_server_id += 1
        arguments = {"round": index + 1, "tool": tool}
        pending = {"id": next_server_id, "callId": call_id, "tool": tool, "arguments": arguments}
        notify("item/started", {
            "threadId": active_thread, "turnId": active_turn,
            "item": {
                "type": "dynamicToolCall", "id": call_id, "namespace": None,
                "tool": tool, "arguments": arguments, "status": "inProgress",
                "contentItems": None, "success": None, "durationMs": None,
            },
        })
        server_request(next_server_id, "item/tool/call", {
            "supportedResultFormat": "structuredContent",
            "threadId": active_thread, "turnId": active_turn, "callId": call_id,
            "namespace": None, "tool": tool, "arguments": arguments,
        })

    try:
        while True:
            raw = sys.stdin.readline()
            if raw == "":
                append_trace({"event": "end", "pid": PID})
                return 0
            line = raw.rstrip("\n")
            message = json.loads(line)
            method = message.get("method")
            request_id = message.get("id")
            params = message.get("params") or {}
            kind = "request" if method and request_id is not None else ("notification" if method else "response")
            if kind == "response":
                round_number += 1
                persist_round()
            append_trace({
                "event": "recv", "pid": PID, "round": round_number, "bytes": len(line.encode("utf-8")) + 1,
                "method": method, "kind": kind, "id": request_id,
            })
            if kind == "response":
                target = pending if pending is not None and pending["id"] == request_id else None
                if target is None:
                    continue
                pending = None
                reply_result = message.get("result", {})
                notify("item/completed", {
                    "threadId": active_thread, "turnId": active_turn,
                    "item": {
                        "type": "dynamicToolCall", "id": target["callId"], "namespace": None,
                        "tool": target["tool"], "arguments": target["arguments"], "status": "completed",
                        "contentItems": reply_result.get("contentItems", []),
                        "success": reply_result.get("success", True), "durationMs": 1,
                    },
                })
                if disconnect_after_calls is not None and tool_calls_started >= disconnect_after_calls:
                    append_trace({"event": "disconnect", "pid": PID})
                    return 0
                if fail_after_calls is not None and tool_calls_started >= fail_after_calls:
                    error = {"message": "fixture failure", "codexErrorInfo": None,
                             "additionalDetails": None, "misalignment": None}
                    notify("error", {"error": error, "willRetry": False, "threadId": active_thread, "turnId": active_turn})
                    notify("turn/completed", {"threadId": active_thread, "turn": {"id": active_turn, "status": "failed", "error": error}})
                    continue
                if tool_queue:
                    issue_next_tool()
                else:
                    finish({"type": "agentMessage", "id": "msg-1", "text": final, "phase": "final_answer"})
                continue
            if method == "initialize":
                result(request_id, {"userAgent": "fixture-1"})
            elif method == "initialized":
                continue
            elif method == "account/read":
                if login_fail:
                    result(request_id, {"account": {"type": "apiKey"}})
                else:
                    result(request_id, {"account": {"type": "chatgpt", "email": "fixture@example.invalid", "planType": "plus"}})
            elif method == "config/read":
                result(request_id, {"config": CONFIGURED.get("config", {})})
            elif method == "thread/start":
                dynamic_mode = "dynamicTools" in params
                active_thread = "thread-" + str(PID)
                append_trace({"event": "thread", "pid": PID, "id": active_thread, "dynamic": dynamic_mode,
                              "tools": [item.get("name") for item in (params.get("dynamicTools") or [])],
                              "baseInstructions": params.get("baseInstructions"),
                              "developerInstructions": params.get("developerInstructions"),
                              "environments": params.get("environments")})
                model = params.get("model") or "default"
                result(request_id, {
                    "modelProvider": "openai", "model": model,
                    "sandbox": {"type": "readOnly", "networkAccess": False},
                    "thread": {"id": active_thread, "modelProvider": "openai", "model": model, "ephemeral": True},
                })
            elif method == "turn/start":
                if saw_turn:
                    round_number += 1
                saw_turn = True
                persist_round()
                active_turn = "turn-" + str(PID) + "-" + str(round_number)
                result(request_id, {"turn": {"id": active_turn, "status": "inProgress", "items": []}})
                if dynamic_mode:
                    scenario = turns_in_scenario[completed_turns] if turns_in_scenario and completed_turns < len(turns_in_scenario) else []
                    completed_turns += 1
                    append_trace({"event": "turn", "pid": PID, "round": round_number, "mode": "dynamic",
                                  "toolCalls": len(scenario), "turnId": active_turn})
                    tool_queue = [(name, index) for index, name in enumerate(scenario)]
                    if tool_queue:
                        issue_next_tool()
                    else:
                        finish({"type": "agentMessage", "id": "msg-1", "text": final, "phase": "final_answer"})
                else:
                    schema = params.get("outputSchema", {}) or {}
                    properties = schema.get("properties", {}) or {}
                    names = (properties.get("tool", {}) or {}).get("enum", [])
                    name = next((item for item in names if item), "")
                    wants_tool = bool(name) and round_number <= legacy_tools
                    append_trace({"event": "turn", "pid": PID, "round": round_number, "mode": "legacy",
                                  "toolCalls": 1 if wants_tool else 0, "outputSchemaMax": 1})
                    if wants_tool:
                        answer = {"text": "", "tool": name, "arguments": "{\"round\":" + str(round_number) + "}"}
                    else:
                        answer = {"text": final, "tool": "", "arguments": "{}"}
                    notify("item/completed", {"threadId": active_thread, "turnId": active_turn,
                                              "item": {"type": "agentMessage", "id": "msg-1",
                                                       "text": json.dumps(answer, ensure_ascii=False),
                                                       "phase": "final_answer"}})
                    notify("turn/completed", {"threadId": active_thread, "turn": {"id": active_turn, "status": "completed"}})
            elif method == "turn/interrupt":
                result(request_id, {})
            else:
                if request_id is not None:
                    send({"id": request_id, "error": {"code": -32601, "message": "Unsupported request"}})
    except Exception as exc:
        append_trace({"event": "error", "pid": PID, "message": repr(exc)})
        return 1


if __name__ == "__main__":
    sys.exit(main())
