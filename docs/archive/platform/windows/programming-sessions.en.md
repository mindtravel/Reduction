# Local programming session driver

[中文](programming-sessions.md) · English

The entry point is `dev/maintenance/session/drive.py`, using the Python 3 standard library. The caller sends one JSON per line via stdin and receives events line by line via stdout. Each line is flushed immediately; ms is monotonic time since startup. session provides a resumable id, delta provides incremental text. exit provides the final full reply, the caller exit code, and the raw subprocess exit code. The caller's abort code is 130 and timeout code is 124. The initiating side reads login state through the existing CLI's user configuration.

| Finding | Local source |
|---|---|
| Codex CLI 0.163.0 supports JSONL output for a single task and session resumption afterward | `codex --version`, `codex exec --help`, `codex exec resume --help` |
| Bidirectional control uses app-server's standard input and output. Threads support start/resume, and an active turn supports steer/interrupt. Text deltas and completion notifications are delivered independently | `codex app-server --help`, `codex app-server generate-ts --out /tmp/reduction-protocol`. Inspect the generated ClientRequest.ts and ServerNotification.ts |
| Claude Code 2.1.325 supports stream-json input/output, partial messages, tool allowlists, and session resumption | `claude --version`, `claude --help`, search for input-format, output-format, include-partial-messages, tools, permission-mode, resume |
| In this test, a second user message that Claude receives during one reasoning pass went into the next round of the same session. Codex can accept steer within the current turn | The measured timelines for the two clients below |

The working directory and workspace access mode are specified by the caller. Codex uses the native sandbox and the never approval policy. Claude uses dontAsk, an explicit tool list, and an empty MCP configuration; read-only mode exposes Read, Glob, and Grep, while writable mode additionally enables Edit and Write. Claude's tool permissions are enforced by the local CLI, cwd specifies the starting directory, and this driver does not establish independent operating-system file isolation. Use trusted local user configuration. stdout is real-time content for the caller, and the caller decides whether to save it.

Run the following commands at the repository root. First create an empty directory as the workspace. Change the CLI to claude to repeat. Use the id from the previous session event with `--resume ID` to resume. The CLI executable must be in PATH.

```bash
export PATH="$HOME/.local/bin:$PATH"
mkdir -p /tmp/reduction-session-demo
(sleep 1; echo '{"send":"Reply with only SECOND instead."}') |
  python3 dev/maintenance/session/drive.py codex 'Reply with only FIRST.' --cwd /tmp/reduction-session-demo --mode read-only --timeout 65
(sleep 3; echo '{"stop":true}') |
  python3 dev/maintenance/session/drive.py codex 'Count slowly from one to a hundred.' --cwd /tmp/reduction-session-demo
```

## Measured timeline

The following are excerpts of terminal output from fixed tasks. Time units are milliseconds. Sessions recorded by the CLIs themselves can be accessed using their own existing resumption mechanisms.

### codex / live

```jsonl
{"ms": 399, "event": "session", "id": "01a1f7f0-6632-7a81-af2a-36e963f8bd16"}
{"ms": 669, "event": "turn/started", "kind": null}
{"ms": 971, "event": "input_sent"}
{"ms": 972, "event": "steered"}
{"ms": 7842, "event": "delta", "text": "SECOND"}
{"ms": 7973, "event": "exit", "code": 0, "process_code": 0, "result": "SECOND"}
```

### codex / stop

```jsonl
{"ms": 401, "event": "session", "id": "01a1f7f0-6634-7372-a16a-c8b361e12fb9"}
{"ms": 668, "event": "turn/started", "kind": null}
{"ms": 2973, "event": "interrupt"}
{"ms": 3005, "event": "exit", "code": 130, "process_code": 0, "result": ""}
```

### codex / resume

```jsonl
{"ms": 641, "event": "session", "id": "01a1f7f0-6632-7a81-af2a-36e963f8bd16"}
{"ms": 651, "event": "turn/started", "kind": null}
{"ms": 3345, "event": "delta", "text": "RES"}
{"ms": 3345, "event": "delta", "text": "UM"}
{"ms": 3345, "event": "delta", "text": "ED"}
{"ms": 3380, "event": "exit", "code": 0, "process_code": 0, "result": "RESUMED"}
```

### claude / live

```jsonl
{"ms": 970, "event": "input_sent"}
{"ms": 1783, "event": "session", "id": "e21acfc9-aeb5-4f36-920c-543969e10b95"}
{"ms": 11585, "event": "delta", "text": "FIRST"}
{"ms": 11765, "event": "turn_result", "success": true}
{"ms": 11774, "event": "session", "id": "e21acfc9-aeb5-4f36-920c-543969e10b95"}
{"ms": 14483, "event": "delta", "text": "SECOND"}
{"ms": 14505, "event": "turn_result", "success": true}
{"ms": 15072, "event": "exit", "code": 0, "process_code": 0, "result": "SECOND"}
```

### claude / stop

```jsonl
{"ms": 1785, "event": "session", "id": "209da231-e95b-49fc-82c6-97e8c3f13637"}
{"ms": 2974, "event": "interrupt"}
{"ms": 4541, "event": "exit", "code": 130, "process_code": 143, "result": ""}
```

### claude / resume

```jsonl
{"ms": 1919, "event": "session", "id": "e21acfc9-aeb5-4f36-920c-543969e10b95"}
{"ms": 7497, "event": "delta", "text": "RESUMED"}
{"ms": 7731, "event": "turn_result", "success": true}
{"ms": 8297, "event": "exit", "code": 0, "process_code": 0, "result": "RESUMED"}
```
