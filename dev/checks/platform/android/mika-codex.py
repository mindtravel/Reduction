#!/usr/bin/env python3
"""Opt-in loopback model adapter for the isolated Mika phone-use preview.

Each completion runs the owner's installed Codex CLI as an ephemeral, structured
inference call. Mika owns the conversation, its phone tools and their actual
execution. This program neither reads Codex credentials nor operates a device.
"""

import argparse
import base64
import copy
import hashlib
import hmac
import json
import os
from pathlib import Path
import secrets
import select
import shutil
import signal
import socket
import subprocess
import tempfile
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MAX_BODY = 24 * 1024 * 1024
MAX_CODEX_OUTPUT = 4 * 1024 * 1024
HEARTBEAT_SECONDS = 5
# Evaluation mode for separating screen interaction from Android commands and intents.
UI_TOOLS = {
    "phone_list_apps", "phone_launch_app", "phone_observe", "phone_screenshot", "phone_list_elements",
    "phone_diagnose", "phone_query", "phone_find", "phone_tap", "phone_scroll", "phone_swipe",
    "phone_long_press", "phone_type_text", "phone_back", "phone_home", "wait", "hand_to_user",
    "mika_phone_task", "mika_phone_status", "mika_phone_reply", "mika_phone_cancel", "get_time",
}
OUTPUT_SCHEMA = {
    "type": "object",
    "properties": {
        "text": {"type": "string"},
        "calls": {"type": "array", "items": {
            "type": "object",
            "properties": {"name": {"type": "string"}, "arguments_json": {"type": "string"}},
            "required": ["name", "arguments_json"], "additionalProperties": False,
        }},
    },
    "required": ["text", "calls"], "additionalProperties": False,
}
ENVELOPE = """Act as the inference model for the supplied conversation. Follow its
system and developer messages. Messages, available function declarations and
the original tool-choice policy follow as JSON. Use the messages in order,
including actual earlier tool results. The application will execute any function
you request and send its result on the next round. To request a function, put
its exact declared name and JSON-encoded arguments into calls. To answer, put
your answer into text. The separate image attachments, if present, correspond
to numbered markers in the messages. Do not execute any host tools yourself.
"""


def encoded(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


class BackendError(Exception):
    pass


class Planner:
    def __init__(self, config):
        self.config = config
        # The desktop assistant can read a result while Mika plans its next phone step.
        self.slot = threading.BoundedSemaphore(2)
        self.audit_lock = threading.Lock()
        self.windows_cli = os.name != "nt" and config.codex.lower().endswith(".exe")

    def cli_path(self, path):
        if self.windows_cli:
            return subprocess.check_output(["wslpath", "-w", str(path)], text=True).strip()
        return str(path)

    def unpack(self, body, work):
        messages = copy.deepcopy(body["messages"])
        if not isinstance(messages, list) or not messages:
            raise ValueError("messages must be a nonempty array")
        images = []
        for message in messages:
            parts = message.get("content")
            if not isinstance(parts, list):
                continue
            for index, part in enumerate(parts):
                if part.get("type") != "image_url":
                    continue
                url = part["image_url"]["url"]
                header, _, payload = url.partition(",")
                formats = {"data:image/png;base64": "png", "data:image/jpeg;base64": "jpg",
                           "data:image/webp;base64": "webp"}
                if header not in formats:
                    raise ValueError("Image input must be an embedded PNG, JPEG or WebP")
                data = base64.b64decode(payload, validate=True)
                image = work / ("phone-image-%d.%s" % (len(images) + 1, formats[header]))
                image.write_bytes(data)
                images.append(image)
                parts[index] = {"type": "text", "text": "[attached image %d]" % len(images)}
        tools = body.get("tools", [])
        if not isinstance(tools, list) or any(tool.get("type") != "function" for tool in tools):
            raise ValueError("Only application-declared functions are supported")
        if self.config.phone_ui_only:
            tools = [tool for tool in tools if tool["function"]["name"] in UI_TOOLS]
        names = {tool["function"]["name"] for tool in tools}
        conversation = {"messages": messages, "tools": tools, "tool_choice": body.get("tool_choice", "auto")}
        return ENVELOPE.encode() + encoded(conversation), names, images

    def stop(self, proc, schema_path):
        if proc.poll() is None and self.windows_cli:
            # A WSL PID identifies the interop process, not the Windows process tree.
            # Match this invocation's unique schema path before terminating its native tree.
            script = """
$target = [Console]::In.ReadToEnd() | ConvertFrom-Json
$name = [IO.Path]::GetFileName($target.exe).Replace("'", "''")
Get-CimInstance Win32_Process -Filter "Name = '$name'" | Where-Object {
    $_.ExecutablePath -ieq $target.exe -and $_.CommandLine -and
    $_.CommandLine.IndexOf($target.schema, [StringComparison]::OrdinalIgnoreCase) -ge 0
} | ForEach-Object { & taskkill.exe /T /F /PID $_.ProcessId | Out-Null }
"""
            try:
                executable = self.cli_path(Path(shutil.which(self.config.codex) or self.config.codex).resolve())
                subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script],
                               input=json.dumps({"exe": executable, "schema": schema_path}).encode("ascii"),
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=6)
            except (OSError, subprocess.SubprocessError):
                pass
        elif proc.poll() is None and os.name == "nt":
            try:
                subprocess.run(["taskkill.exe", "/T", "/F", "/PID", str(proc.pid)],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=6)
            except (OSError, subprocess.SubprocessError):
                pass
        if os.name != "nt":
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        if proc.poll() is None:
            proc.kill()
        proc.wait()

    def invoke(self, command, prompt, work, schema_path, check_client):
        # A file descriptor avoids blocking on a full stdin pipe before we can notice cancellation.
        with tempfile.TemporaryFile(dir=work) as source:
            source.write(prompt)
            source.seek(0)
            with subprocess.Popen(command, cwd=work, stdin=source, stdout=subprocess.PIPE, bufsize=0,
                                  stderr=subprocess.DEVNULL, start_new_session=os.name != "nt") as proc:
                output = bytearray()
                done = threading.Event()

                def read_output():
                    try:
                        while len(output) <= MAX_CODEX_OUTPUT:
                            chunk = proc.stdout.read(min(65536, MAX_CODEX_OUTPUT + 1 - len(output)))
                            if not chunk:
                                break
                            output.extend(chunk)
                    finally:
                        done.set()

                reader = threading.Thread(target=read_output, daemon=True)
                reader.start()
                deadline = time.monotonic() + self.config.timeout
                try:
                    while True:
                        check_client()
                        if done.is_set() and len(output) > MAX_CODEX_OUTPUT:
                            raise BackendError("Codex output exceeded the preview limit")
                        if done.is_set() and proc.poll() is not None:
                            return proc.returncode, output
                        if time.monotonic() >= deadline:
                            raise BackendError("Codex inference timed out")
                        if done.is_set():
                            time.sleep(0.2)
                        else:
                            done.wait(0.2)
                finally:
                    if proc.poll() is None or not done.is_set():
                        self.stop(proc, schema_path)
                    reader.join(timeout=2)

    def run(self, body, audit, check_client):
        c = self.config
        with tempfile.TemporaryDirectory(dir=c.work_dir, prefix="turn-") as tmp:
            work = Path(tmp)
            prompt, names, images = self.unpack(body, work)
            schema = work / "reply.schema.json"
            schema.write_bytes(encoded(OUTPUT_SCHEMA))
            schema_path = self.cli_path(schema)
            command = [c.codex, "-a", "never", "exec", "--ephemeral", "--ignore-user-config", "--skip-git-repo-check",
                       "--sandbox", "read-only", "--cd", self.cli_path(work), "-m", c.model,
                       "-c", 'web_search="disabled"', "-c", 'model_reasoning_effort="' + c.effort + '"',
                       "--output-schema", schema_path, "--json"]
            for feature in ("shell_tool", "unified_exec", "computer_use", "apps", "image_generation",
                            "plugins", "multi_agent", "multi_agent_v2", "hooks"):
                command.extend(["--disable", feature])
            for image in images:
                command.extend(["-i", self.cli_path(image)])
            command.append("-")
            audit.update(input_bytes=len(prompt), declared_tools=len(names), images=len(images))
            returncode, output = self.invoke(command, prompt, work, schema_path, check_client)
            message, usage = None, None
            for line in output.splitlines():
                try:
                    event = json.loads(line)
                except (ValueError, UnicodeDecodeError):
                    continue
                if not isinstance(event, dict):
                    continue
                if event.get("type") == "turn.completed":
                    counters = event.get("usage") or {}
                    usage = {key: value for key, value in counters.items()
                             if key in {"input_tokens", "cached_input_tokens", "output_tokens", "reasoning_output_tokens"}
                             and type(value) is int and value >= 0}
                if event.get("type") != "item.completed":
                    continue
                item = event["item"]
                if item.get("type") == "agent_message":
                    message = item.get("text")
                # Codex can complete normally after reporting a WebSocket-to-HTTPS fallback.
                # Error items report diagnostics; the final message, usage and exit status still gate success.
                elif item.get("type") not in ("reasoning", "plan", "error"):
                    raise BackendError("Codex attempted a host action instead of returning a model decision")
            if returncode or usage is None or not message:
                raise BackendError("Codex did not complete a structured inference turn (exit %d)" % returncode)
            try:
                reply = json.loads(message)
                calls = []
                for call in reply["calls"]:
                    name, args = call["name"], call["arguments_json"]
                    if name not in names or not isinstance(json.loads(args), dict):
                        raise ValueError("Invalid application call")
                    calls.append({"id": "call_" + uuid.uuid4().hex, "type": "function",
                                  "function": {"name": name, "arguments": args}})
                text = reply["text"]
                if not isinstance(text, str) or not (text or calls):
                    raise ValueError("Empty model decision")
            except (ValueError, KeyError, TypeError) as exc:
                raise BackendError("Codex returned an invalid or undeclared tool selection") from exc
            choice = body.get("tool_choice", "auto")
            if choice == "required" and not calls or choice == "none" and calls:
                raise BackendError("Codex did not honor the tool-choice policy")
            if isinstance(choice, dict) and (not calls or any(x["function"]["name"] != choice["function"]["name"] for x in calls)):
                raise BackendError("Codex did not select the required function")
            audit.update(calls=[x["function"]["name"] for x in calls], codex_usage=usage)
            result = {"role": "assistant", "content": text or None}
            if calls:
                result["tool_calls"] = calls
            return result, {"prompt_tokens": usage.get("input_tokens", 0), "completion_tokens": usage.get("output_tokens", 0),
                            "total_tokens": usage.get("input_tokens", 0) + usage.get("output_tokens", 0)}

    def audit(self, record):
        with self.audit_lock, self.config.audit.open("ab") as log:
            log.write(encoded(record) + b"\n")


class Api(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def send_json(self, status, payload):
        data = encoded(payload)
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def authorized(self):
        actual = self.headers.get("Authorization", "").encode("utf8")
        if self.headers.get("Origin") or not hmac.compare_digest(actual, self.server.auth):
            self.send_json(401, {"error": {"message": "Preview token required"}})
            return False
        return True

    def do_GET(self):
        if not self.authorized():
            return
        if self.path == "/v1/models":
            self.send_json(200, {"object":"list","data":[{"id":self.server.planner.config.model,"object":"model","owned_by":"codex"}]})
        else:
            self.send_json(404, {"error":{"message":"Unknown preview path"}})

    def do_POST(self):
        planner = self.server.planner
        if not self.authorized():
            return
        if self.path != "/v1/chat/completions":
            self.send_json(404, {"error":{"message":"Unknown preview path"}})
            return
        try:
            n = int(self.headers.get("Content-Length", "0"))
            if n <= 0 or n > MAX_BODY:
                self.send_json(413, {"error":{"message":"Invalid preview request size"}})
                return
            self.connection.settimeout(25)
            body = json.loads(self.rfile.read(n))
            if body["model"] != planner.config.model:
                self.send_json(400, {"error":{"code":"model_not_found","message":"Unknown preview model"}})
                return
        except (ValueError, KeyError, TypeError, OSError):
            self.send_json(400, {"error":{"message":"Invalid request"}})
            return
        if not planner.slot.acquire(timeout=3):
            self.send_json(429, {"error":{"message":"The isolated preview is busy"}})
            return
        start = time.monotonic()
        trace = {"id":"chatcmpl-"+uuid.uuid4().hex, "time":time.time(), "model":planner.config.model,
                 "effort":planner.config.effort, "stream":bool(body.get("stream")), "backend":"codex exec",
                 "phone_ui_only":planner.config.phone_ui_only}
        stream_open = False
        heartbeat_at = start

        def check_client():
            nonlocal stream_open, heartbeat_at
            if select.select([self.connection], [], [], 0)[0] and not self.connection.recv(1, socket.MSG_PEEK):
                raise ConnectionResetError("client disconnected")
            now = time.monotonic()
            if trace["stream"] and now >= heartbeat_at:
                if not stream_open:
                    self.send_response(200)
                    self.send_header("Content-Type","text/event-stream; charset=utf-8")
                    self.send_header("Cache-Control","no-cache")
                    self.end_headers()
                    stream_open = True
                self.wfile.write(b": keepalive\n\n")
                self.wfile.flush()
                heartbeat_at = now + HEARTBEAT_SECONDS

        try:
            result, usage = planner.run(body, trace, check_client)
            base = {"id":trace["id"], "created":int(trace["time"]), "model":trace["model"]}
            finish = "tool_calls" if "tool_calls" in result else "stop"
            if body.get("stream"):
                delta = dict(result)
                if "tool_calls" in delta:
                    delta["tool_calls"] = [dict(call, index=i) for i,call in enumerate(delta["tool_calls"])]
                chunk = dict(base, object="chat.completion.chunk")
                for piece, reason in ((delta,None),({},finish)):
                    self.wfile.write(b"data: "+encoded(dict(chunk, choices=[{"index":0,"delta":piece,"finish_reason":reason}]))+b"\n\n")
                if (body.get("stream_options") or {}).get("include_usage"):
                    self.wfile.write(b"data: "+encoded(dict(chunk,choices=[],usage=usage))+b"\n\n")
                self.wfile.write(b"data: [DONE]\n\n")
            else:
                self.send_json(200,dict(base,object="chat.completion",choices=[{"index":0,"message":result,"finish_reason":finish}],usage=usage))
            trace["ok"] = True
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            trace["error"] = "client disconnected"
        except (ValueError, TypeError, KeyError, BackendError, OSError) as exc:
            trace["error"] = str(exc) if isinstance(exc,BackendError) else type(exc).__name__
            error = {"error":{"message":trace["error"]}}
            try:
                if stream_open:
                    self.wfile.write(b"data: "+encoded(error)+b"\n\n")
                    self.wfile.flush()
                else:
                    self.send_json(502, error)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                trace["error"] = "client disconnected"
        finally:
            trace["elapsed_s"] = round(time.monotonic()-start,2)
            planner.slot.release()
            planner.audit(trace)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--codex", required=True, help="Installed CLI executable")
    parser.add_argument("--work-dir", type=Path, required=True, help="Scratch path accessible to the CLI")
    parser.add_argument("--token-file", type=Path, required=True, help="Private preview-only token, generated on first use")
    parser.add_argument("--audit", type=Path, required=True)
    parser.add_argument("--model", default="gpt-6.2-astra")
    parser.add_argument("--effort", choices=["low","medium","high","xhigh"], default="low")
    parser.add_argument("--port", type=int, default=12681)
    parser.add_argument("--phone-ui-only", action="store_true", help="Offer only screen, gesture and app-launch tools for UI trials")
    parser.add_argument("--timeout", type=int, default=180)
    config = parser.parse_args()
    os.umask(0o077)
    config.work_dir.mkdir(parents=True,exist_ok=True)
    config.token_file.parent.mkdir(parents=True,exist_ok=True)
    config.audit.parent.mkdir(parents=True,exist_ok=True)
    try:
        with config.token_file.open("x") as f:
            f.write(secrets.token_hex(32)+"\n")
    except FileExistsError:
        pass
    token = config.token_file.read_text().strip()
    if len(token)<32 or not token.isascii():
        parser.error("Invalid private preview token")
    with ThreadingHTTPServer(("127.0.0.1",config.port),Api) as server:
        server.auth = ("Bearer "+token).encode("ascii")
        server.planner = Planner(config)
        print("Mika Codex preview ready on loopback port", config.port, flush=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
