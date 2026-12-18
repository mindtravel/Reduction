#!/usr/bin/env python3
"""Fake Codex App Server over stdio for isolated benchmark and protocol tests."""
import json
import os
import sys
import time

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
if "--version" in sys.argv:
    append_trace({"event": "version", "pid": PID, "args": sys.argv})
    nested = CONFIGURED.get("config") or {}
    print(CONFIGURED.get("cli_version") or nested.get("cli_version") or "codex-cli 0.177.4")
    sys.exit(0)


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
    append_trace({"event": "start", "pid": PID, "args": sys.argv})
    state = read_state()
    round_number = state.get("rounds", 0) + 1
    call_number = state.get("calls", 0)
    saw_turn = False
    pending = None
    next_server_id = 1000
    active_thread = None
    active_turn = None
    dynamic_mode = False
    tool_calls_started = 0
    completed_turns = 0
    tool_queue = []
    nested_config = CONFIGURED.get("config", {}) or {}
    def option(name, default=None):
        if name in CONFIGURED:
            return CONFIGURED[name]
        return nested_config.get(name, default)
    turns_in_scenario = option("turns")
    final = option("final", "done")
    login_fail = option("login_fail", False)
    fail_after_calls = option("fail_after_calls")
    disconnect_after_calls = option("disconnect_after_calls")
    legacy_tools = option("legacyTools", len((turns_in_scenario or [[]])[0]))
    stall_before_turn_response_ms = option("stall_before_turn_response_ms", 0)
    sleep_after_response_ms = option("sleep_after_response_ms", 0)
    transport_retries = option("transport_retries", 0)
    transport_retry_gap_ms = option("transport_retry_gap_ms", 0)
    delay_between_calls_ms = option("delay_between_calls_ms", 0)
    account_switch_after_calls = option("account_switch_after_calls")
    thread_model_override = option("thread_model_override")
    thread_model_omit = option("thread_model_omit", False)
    account_switch_after_thread = option("account_switch_after_thread", False)
    api_after_turns = option("api_after_turns")
    instruction_sources = option("instruction_sources", [])
    ignore_thread_features = option("ignore_thread_features", False)
    configured_features = CONFIGURED.get("feature_catalog")
    if configured_features is None:
        base_features = (CONFIGURED.get("config") or {}).get("features") or {}
        configured_features = [
            {"name": name, "stage": "stable", "enabled": value is True, "defaultEnabled": value is True}
            for name, value in base_features.items()
        ]
    feature_rows = [dict(item) for item in configured_features]
    thread_features = {}

    def persist_round():
        write_state({"rounds": round_number, "calls": call_number})

    def finish(answer):
        notify("item/completed", {"threadId": active_thread, "turnId": active_turn, "item": answer})
        notify("turn/completed", {"threadId": active_thread, "turn": {"id": active_turn, "status": "completed"}})

    def issue_next_tool():
        nonlocal pending, next_server_id, tool_calls_started, call_number
        tool, index = tool_queue.pop(0)
        tool_calls_started += 1
        call_number += 1
        write_state({"rounds": round_number, "calls": call_number})
        call_id = "call-" + str(call_number)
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
        append_trace({"event": "toolCall", "pid": PID, "callId": call_id, "tool": tool, "round": round_number})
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
            recv_event = {
                "event": "recv", "pid": PID, "round": round_number, "bytes": len(line.encode("utf-8")) + 1,
                "method": method, "kind": kind, "id": request_id,
            }
            if method == "turn/start":
                recv_event["input"] = params.get("input")
            if method == "thread/inject_items":
                recv_event["items"] = params.get("items")
            append_trace(recv_event)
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
                if account_switch_after_calls is not None and tool_calls_started >= account_switch_after_calls:
                    notify("account/updated", {"authMode": "apiKey", "planType": None})
                    continue
                if sleep_after_response_ms:
                    time.sleep(sleep_after_response_ms / 1000.0)
                if fail_after_calls is not None and tool_calls_started >= fail_after_calls:
                    error = {"message": "fixture failure", "codexErrorInfo": None,
                             "additionalDetails": None, "misalignment": None}
                    notify("error", {"error": error, "willRetry": False, "threadId": active_thread, "turnId": active_turn})
                    notify("turn/completed", {"threadId": active_thread, "turn": {"id": active_turn, "status": "failed", "error": error}})
                    continue
                if tool_queue:
                    if delay_between_calls_ms:
                        time.sleep(delay_between_calls_ms / 1000.0)
                    issue_next_tool()
                else:
                    finish({"type": "agentMessage", "id": "msg-1", "text": final, "phase": "final_answer"})
                continue
            if method == "initialize":
                result(request_id, {"userAgent": option("user_agent", "codex-cli 0.177.4")})
            elif method == "initialized":
                continue
            elif method == "account/read":
                if login_fail or (account_switch_after_thread and active_thread is not None) or \
                        (api_after_turns is not None and completed_turns >= api_after_turns):
                    result(request_id, {"account": {"type": "apiKey"}})
                else:
                    result(request_id, {"account": {"type": "chatgpt", "email": "fixture@example.invalid", "planType": "plus"}})
            elif method == "config/read":
                result(request_id, {"config": CONFIGURED.get("config", {})})
            elif method == "model/list":
                rows = CONFIGURED.get("models") or [
                    {"model": "gpt-6.3-astra", "inputModalities": ["text", "image"]}
                ]
                result(request_id, {"data": rows, "nextCursor": None})
            elif method == "experimentalFeature/list":
                overrides = {} if ignore_thread_features else (thread_features.get(params.get("threadId")) or {})
                data = []
                for row in feature_rows:
                    item = dict(row)
                    if item.get("name") in overrides:
                        item["enabled"] = bool(overrides[item["name"]])
                    data.append(item)
                result(request_id, {"data": data, "nextCursor": None})
            elif method == "thread/start":
                dynamic_mode = "dynamicTools" in params
                active_thread = "thread-" + str(PID)
                thread_config = params.get("config") or {}
                thread_features[active_thread] = thread_config.get("features") or {}
                append_trace({"event": "thread", "pid": PID, "id": active_thread, "dynamic": dynamic_mode,
                              "tools": [item.get("name") for item in (params.get("dynamicTools") or [])],
                              "requestedModel": params.get("model"),
                              "sandbox": params.get("sandbox"),
                              "ephemeral": params.get("ephemeral"),
                              "baseInstructions": params.get("baseInstructions"),
                              "developerInstructions": params.get("developerInstructions"),
                              "environments": params.get("environments"),
                              "config": params.get("config")})
                model = params.get("model") or "default"
                actual_model = thread_model_override if thread_model_override is not None else model
                thread_payload = {"id": active_thread, "modelProvider": "openai", "ephemeral": True}
                response_payload = {
                    "modelProvider": "openai",
                    "sandbox": {"type": "readOnly", "networkAccess": False},
                    "instructionSources": instruction_sources,
                    "thread": thread_payload,
                }
                if not thread_model_omit:
                    response_payload["model"] = actual_model
                    thread_payload["model"] = actual_model
                result(request_id, response_payload)
            elif method == "turn/start":
                if saw_turn:
                    round_number += 1
                saw_turn = True
                persist_round()
                active_turn = "turn-" + str(PID) + "-" + str(round_number)
                if stall_before_turn_response_ms:
                    time.sleep(stall_before_turn_response_ms / 1000.0)
                result(request_id, {"turn": {"id": active_turn, "status": "inProgress", "items": []}})
                if transport_retries and completed_turns == 0:
                    # Mirrors a real 0.179 turn whose WebSocket transport fails before the HTTPS fallback.
                    for attempt in range(2, transport_retries + 1):
                        if transport_retry_gap_ms:
                            time.sleep(transport_retry_gap_ms / 1000.0)
                        notify("error", {"error": {"message": "Reconnecting... %d/%d" % (attempt, transport_retries),
                                                   "codexErrorInfo": {"responseStreamDisconnected": {"httpStatusCode": None}},
                                                   "additionalDetails": "stream disconnected before completion"},
                                         "willRetry": True, "threadId": active_thread, "turnId": active_turn})
                    if transport_retry_gap_ms:
                        time.sleep(transport_retry_gap_ms / 1000.0)
                    notify("warning", {"threadId": active_thread,
                                       "message": "Falling back from WebSockets to HTTPS transport."})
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
            elif method == "thread/inject_items":
                append_trace({"event": "inject", "pid": PID, "count": len(params.get("items") or [])})
                result(request_id, {})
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
