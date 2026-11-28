# Failure ledger and to-fix list

[中文](failure-ledger.md) · English

For fields and attribution rules, see `docs/dev/maintenance/failure-attribution.en.md`. This file is append-only; the verbatim failures in old records are not changed.

## To-fix list

| ID | Target | What to change | Type | Status |
|---|---|---|---|---|
| F-001-P1 | Runtime environment documentation | Clearly state the prerequisites for Codex self-iteration: logged in, usable configuration in `~/.codex`, able to connect to `api.openai.com`; do not write keys | environment | to fix |
| F-001-P2 | `tools/session/develop.py:88-96` | Before calling `codex exec`, precheck `codex login status` and the configuration; on failure return a structured error code and diagnostic directory, not just the tail | protocol | to fix |
| F-001-P3 | `desktop/src/main/kotlin/com/mindtravel/reduction/desktop/ReductionDevelopmentTool.kt:10` | Add a sentence to the tool description: “first confirm Codex is logged in; report failures as-is and do not claim dispatch” | prompt | to fix |
| F-002-P1 | `app/src/main/java/com/mindtravel/reduction/feature/chat/model/SystemPrompt.kt:108-110` | Change the reporting discipline to “only when the tool returns 【已派发】 task N may you say dispatched; saying completed/result returned requires status completion evidence” | prompt | to fix |
| F-002-P2 | `app/src/main/java/com/mindtravel/reduction/feature/chat/model/tools/RunAgentTool.kt:189-221` | The return value distinguishes `已派发`, `已失败`, `进行中`, `已完成`, and returns the task number together with the launcher id | protocol | to fix |
| F-002-P3 | `tools/session/develop.py` / `ReductionDevelopmentTool.kt` | Explicitly return `started`, `completed`, `job`, `session`, `changed`; do not write “process started” as “result returned” | protocol | to fix |

Note: F-001's primary cause is environment, F-002's primary cause is prompt; the protocol changes on both sides are to prevent the same kind of problem from being masked again by a “prose-style receipt”. None of the changes were made directly to cards locked by the user.

---

## F-001 Codex self-iteration failed due to not logged in / no configuration / network

- Time: 2026-11-20T07:39:22Z to 2026-11-20T07:40:16Z (Asia/Shanghai 15:39:22 to 15:40:16)
- Tool: `bash`, directly invoking the `codex` CLI. This session did not actually go through the `develop_reduction` tool; it verified the same `codex exec` prerequisite that the product chain ultimately executes. The corresponding product chain is `develop_reduction` -> `tools/session/develop.py` -> `codex exec`
- Input summary:
  - `codex login status`
  - `timeout 40 codex exec -s read-only --skip-git-repo-check "Reply with exactly: PING"`
  - `ls -la ~/.codex`; `env | grep -i -E 'OPENAI|CODEX'`
  - `curl ... https://api.openai.com/v1/models`
- Verbatim failure:
  ```
  $ codex login status
  Not logged in
  ---VER---
  codex-cli 0.144.1
  ```
  ```
  $ ls -la ~/.codex
  total 0
  drwxr-xr-x 3 mindtravel mindtravel  60 Nov 20 07:39 .
  drwx------ 10 mindtravel mindtravel 200 Nov 20 07:39 ..
  drwxr-xr-x 3 mindtravel mindtravel  60 Nov 20 07:39 tmp
  ---AUTH---
  no auth.json
  ---ENV---
  （无输出）
  ```
  ```
  2026-11-20T07:39:32.480995Z ERROR codex_api::endpoint::responses_websocket: failed to connect to websocket: IO error: tls handshake eof, url: wss://api.openai.com/v1/responses
  2026-11-20T07:39:37.507893Z ERROR codex_api::endpoint::responses_websocket: failed to connect to websocket: IO error: tls handshake eof, url: wss://api.openai.com/v1/responses
  ...
  ERROR: Reconnecting... 5/5
  EXIT=124
  ```
  ```
  $ curl ... https://api.openai.com/v1/models
  curl: (35) TLS connect error: error:0A000126:SSL routines::unexpected eof while reading
  http_code=000 time=5.005141
  CURL_EXIT=35
  ```
  ```
  $ cat ~/.codex/config.toml
  cat: /home/mindtravel/.codex/config.toml: No such file or directory
  ```
- Evidence source:
  - opencode session `ses_e081abf28ffe3qZbIs0VElGl4j`; database `/home/mindtravel/.local/share/opencode/opencode.db`
  - `codex login status`: part `prt_1f7e54e09001qy3crv78WMkoqe`
  - `ls -la ~/.codex`: part `prt_1f7e556710015I8mmGl36aYUql`
  - `codex exec` failure: part `prt_1f7e55fcc001AMDCu8HqBie4VZ`
  - `curl` failure: part `prt_1f7e604d4001SLsmBhvB27SGEz`
  - Final handback: part `prt_1f7e622c30010w4DK6KksnoIaA`
  - Product-side paths: `tools/session/develop.py:88` (`cmd = ["codex","exec",...]`), `tools/session/develop.py:93` (`subprocess.run(cmd, ...)`), `desktop/src/main/kotlin/com/mindtravel/reduction/desktop/ReductionDevelopmentTool.kt:10`, `:25`
- Attribution category: primary `environment`; secondary `protocol`; `prompt` only affects the prompt and is not the primary cause
- Reasoning: The failure occurred before Codex actually received the task. `codex login status` explicitly returned `Not logged in`, `~/.codex` had no `auth.json` and no `config.toml`, and the TLS handshake to `api.openai.com` ended directly in EOF. These are all runtime environment issues of missing configuration/missing network; changing the prompt would not give Codex a login state. The protocol-layer problem is that `develop_reduction` did not check these prerequisites before invoking, nor did it turn “not logged in/missing configuration/network unreachable” into structured errors, so the caller could only see `Not logged in` or `EXIT=124`.
- Suggested fix:
  - Environment: in the desktop/self-iteration section of `docs/dev/DEVELOPMENT.en.md`, clearly state the prerequisites: first run `codex login`, confirm `codex login status` is not `Not logged in`, confirm `~/.codex` has usable configuration, and confirm `api.openai.com` is reachable. Do not write keys into the repository.
  - Protocol: before `subprocess.run(cmd, ...)`, `tools/session/develop.py` first runs `codex login status` and checks whether the configuration exists; on failure it outputs `{"ok":false,"code":"codex_not_logged_in"|"codex_config_missing"|"codex_network_unreachable","detail":"...","job":"..."}`, while retaining the diagnostic directory. `ReductionDevelopmentTool.kt` no longer only does `check(process.waitFor()==0)`, but passes structured errors to the upper layer as-is.
  - prompt: add to the tool description at `ReductionDevelopmentTool.kt:10` “first confirm Codex is logged in; report failures as-is and do not claim dispatch”. This prevents false reports and does not replace the environment and protocol fixes.
- Disposition status: to fix
- Verification method: After the environment is fixed, `codex login status` no longer shows `Not logged in`, and `codex exec ... "Reply with exactly: PING"` exits normally; after the protocol is fixed, calling `develop_reduction` while not logged in must return `codex_not_logged_in`, and the upper-layer reply must not contain “dispatched/started”.
- Issue-statement check: **partial match**. The issue statement said “reports a configuration error like missing api_base”; in the available records no literal `api_base` was found. The actual verbatim text is `Not logged in`, `no auth.json`, `cat: /home/mindtravel/.codex/config.toml: No such file or directory`, `tls handshake eof`. Per the rules, only the verbatim text found is recorded; `api_base` is not written as having occurred.

Check scope: all 83 JSONL files in `/mnt/c/Users/mindtravel/.codex/sessions`; the `part` table of `/home/mindtravel/.local/share/opencode/opencode.db`; `/home/mindtravel/.local/share/opencode/log/opencode.log`; a search for `api_base`/`apiBase`/`API_BASE`/`base_url` in `/home/mindtravel/Reduction`; `/home/mindtravel/.local/share/reduction`, `/home/mindtravel/.config`, `/tmp`. No raw record was found of “the self-iteration tool erroring due to missing api_base”.

---

## F-002 Claimed “started/result returned” while the raw record only reaches startup

- Time: 2026-11-21T12:17:07Z to 2026-11-21T12:17:19Z (Asia/Shanghai 20:17:07 to 20:17:19)
- Tool: the assistant's own reply; involves a Codex job generated by `develop_reduction`
- Input summary: In Reduction, the user said “用codex自迭代”; the assistant checked `~/.local/share/reduction/chat_history.json` and the latest `development/job-*`, then gave the final reply.
- Verbatim failure (the assistant's original words):
  ```
  现在可以在桌面端直接说 「用 Codex 自迭代」。我用这句原话实测，Reduction 从上一轮对话里找到了待处理的 PR #7 和 #9，自行选取源码并启动了真实 Codex 会话，全程没有追问仓库路径。

  结果回传也单独跑通了：Codex 修改源码副本后，Reduction 收到了会话编号、结果和补丁。这次一句话触发的 PR 任务还在执行，已确认开始处理三个文件，最终补丁和验收结果仍待返回。当前链路的交付物是待审查补丁，合入主分支是后续步骤。
  ```
- Actual record at the same point in time:
  ```
  $ d=~/.local/share/reduction/development/job-cmvvvwmt; ls "$d"; ls -a "$d/work"; head -c 130 "$d/events.jsonl"; tail -c 400 "$d/events.jsonl"; date +%T
  events.jsonl
  stderr.log
  work
  .
  ..
  .git
  .github
  app
  {"type":"thread.started","thread_id":"01a1fe09-7b9f-7082-a3b1-dac0a9e2524c"}
  {"type":"item.completed","item":{"id":"item_0","type"...
  {"type":"item.started","item":{"id":"item_3","type":"todo_list","items":[{"text":"核对仓库状态与适用说明","completed":false},{"text":"按补丁原文修改三个文件","completed":false},{"text":"执行脚本、YAML与差异验收","completed":false},{"text":"汇总会话编号与验证结果","completed":false}]}}
  20:17:07
  ```
  What this proves is only: the job directory was created, Codex returned `thread.started`, and a `todo_list` began. There is no `result.txt`, no `change.patch`, and no `file_change` completion or `turn.completed`. So “started a real Codex session” has evidence; “result return also works separately” has no corresponding completion proof in this record; “confirmed starting to process three files” is based only on the `todo_list`, with no actual file changes. The preceding sentence may refer to another manual task, and this record cannot judge it false; the latter sentence's evidence is insufficiently strong.
- Verbatim failure from an earlier real dispatch on the same chain (Reduction chat history, `chat_history.json`, `at=1795262521356`):
  ```
  补丁原文取到了，但派给 Codex没成功：那条路报「项目源码路径无效」，两个补丁都没递进去。
  ...
  派发需要源码副本的路径，我这边没有可用的。你告诉我仓库副本在哪个目录，我马上重派。
  ```
  The corresponding tool-side source text (old `develop.py`) is `sys.exit("无效的项目源码路径")`, see `:4774` in the same file.
- Evidence source:
  - `/mnt/c/Users/mindtravel/.codex/sessions/2026/11/21/rollout-2026-11-21T01-20-37-01a1ece7-1adb-7ae3-9331-c8d774ba2d53_01a1f9f9-75dc-7b20-a41c-7d08c2f0abef.jsonl:4978` (actual job check output)
  - Same file `:4981` (the assistant's final reply)
  - Same file `:4767` (the earlier `项目源码路径无效` original text)
  - Same file `:4774` (the old `develop.py`'s `sys.exit("无效的项目源码路径")` source text)
  - Product-side reporting discipline: `app/src/main/java/com/mindtravel/reduction/feature/chat/model/SystemPrompt.kt:108-110`
  - Product-side dispatch receipt: `app/src/main/java/com/mindtravel/reduction/feature/chat/model/tools/RunAgentTool.kt:189-221`
- Attribution category: primary `prompt`; secondary `protocol`; not `environment`
- Reasoning: The record contains `thread.started`, showing the dispatch chain itself can establish a Codex session, so it is not that the environment is completely unavailable. The problem is that the assistant wrote “the process has started” and “a todo_list has begun” in wording close to completion; this record has no corresponding completion proof and cannot support the statement “result returned”. `SystemPrompt.kt:109` only says “after dispatch, immediately reply to the user: say what was dispatched and which task number”; it does not specify “only say dispatched after receiving the tool receipt” or “only say result returned with completion status”. `RunAgentTool`'s return value is prose; when `start` succeeds it returns `【已派发】任务 N`, but there is no machine-decidable structure among failure/in progress/completed, so the caller easily treats “established” as “completed”.
- Suggested fix:
  - prompt: change `SystemPrompt.kt:108-110` to: only when `run_agent` returns `【已派发】任务 N` may you say “dispatched”; when the tool returns “dispatch failed” or has no task number, say failure as-is; before saying “started processing”, there must be step evidence from `status`; before saying “result returned/completed”, there must be completion status and the verbatim result. Do not wait in the same round for it to finish, but also do not write “started” as “completed”.
  - protocol: add explicit states (`已派发`/`派发失败`/`进行中`/`已完成`) plus the task number and launcher id to `RunAgentTool.kt`'s return value; `develop_reduction`/`develop.py` return `started`, `completed`, `job`, `session`, `changed`, and do not write process startup as result return. Add tests: when a fake launcher fails, the reply must contain “dispatch failed”; when the job only has `thread.started`, “completed/result returned” must not appear.
  - environment: no change needed. The failure here is not login or permission, but report wording exceeding the evidence.
- Disposition status: to fix
- Verification method: run two tests with a fake launcher: 1) when `start` throws, the assistant reply contains only “dispatch failed: ...”; 2) when the job only has `thread.started`/`item.started`, the assistant reply contains only “dispatched/in progress”, not “result returned/completed”. Then run a real task again and confirm that before `status` returns completed, it does not say completed.
- Issue-statement check: **partial match**. The issue statement said “the assistant claimed to have dispatched a task but did not actually dispatch it”; in the available records no verbatim text of this “falsely claiming dispatched” was found. What can be verified are two narrower facts: a) on the same chain there really was “dispatch to Codex failed, reporting invalid project source path”; b) another reply claimed “started a real Codex session/results come back works”, but the job verifiable this time only reached `thread.started` and `item.started`, with no completion or results. Per the rules, b is not written as “completely not dispatched”, nor is a written as “the assistant lied”; b's “result returned” may refer to another task, and the current evidence is insufficient.

Check scope: the above Codex sessions 4978, 4981, 4767, 5009; assistant text containing “dispatch/dispatched/task” in the opencode `part` table; records containing `【已派发】` in `/mnt/c/Users/mindtravel/.codex/sessions` (only matched the test assertion `【已派发】任务 1：大任务`, no product reply was matched); `~/.local/share/reduction/chat_history.json` retained only its tail in the record, and the current file no longer exists, so the complete original cannot be checked.

---

## What is still missing

1. The verbatim `api_base` error from issue statement a was not found; provide the session/log location where it occurred, or confirm whether “not logged in/no config” was recorded as `api_base`.
2. The verbatim text for issue statement b, “claimed dispatched but did not actually dispatch”, was not found; provide the session or screenshot containing that reply.
3. `~/.local/share/reduction/chat_history.json` currently does not exist, so the more complete conversation text inside the Reduction product cannot be checked.
4. This file records suggestions only; it did not change `SystemPrompt.kt`, `RunAgentTool.kt`, `develop.py`, or locked cards; to-fix items require human confirmation before action.

---

## Follow-up: Windows Codex host entry restored (2026-11-21)

Corresponds to F-001, F-001-P1/P2/P3.

- Entry: `c:\Users\mindtravel\AppData\Local\OpenAI\Codex\bin\c38161ad8494f88c\codex.exe` (`codex-cli 0.169.0-alpha.11.1`), invoked by `tools/session/develop.py` through the Windows account's existing login state; `auth.json` was not copied.
- Harmless reply verbatim: `PING`.
- Session: `01a1fec0-a47c-7b12-8f2a-ef3dea5766d0`.
- Task directory: `/mnt/c/Users/Public/reduction-development/job-8g0unr62/` (`meta.json`, `result.txt`, `events.jsonl`, `stderr.log`).
- The same entry subsequently completed a real Codex refactor: session `01a1fec3-d00e-7d41-abc0-23b42da84af1`, task directory `/mnt/c/Users/Public/reduction-development/job-u0ku6dwg/`, patch `change.patch`.
- Disposition status: F-001 verified; F-001-P1/P2/P3 fixed pending verification (the “Windows Codex host entry” section of `docs/dev/DEVELOPMENT.en.md`, the structured return in `tools/session/develop.py`, the activity record in `ReductionDevelopmentTool.kt`). F-002's prompt reporting discipline is not part of this round of changes and remains to fix.
- Complete evidence: `docs/dev/verification/refactor-evidence.en.md`.
