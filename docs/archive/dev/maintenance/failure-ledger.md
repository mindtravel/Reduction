# 失败记录与待改清单

中文 · [English](failure-ledger.en.md)

字段和归因规则见 `docs/dev/maintenance/failure-attribution.md`。本文件只追加记录；旧记录的失败原文不改。

## 待改清单

| 编号 | 目标 | 改什么 | 类型 | 状态 |
|---|---|---|---|---|
| F-001-P1 | 运行环境说明 | 写清 Codex 自迭代的前置条件：已登录、`~/.codex` 有可用配置、能连到 `api.openai.com`；不写密钥 | environment | 待改 |
| F-001-P2 | `tools/session/develop.py:88-96` | 调 `codex exec` 前预检 `codex login status` 和配置；失败返回结构化错误码与诊断目录，不只回传 tail | protocol | 待改 |
| F-001-P3 | `desktop/src/main/kotlin/com/mindtravel/reduction/desktop/ReductionDevelopmentTool.kt:10` | 工具说明补一句“先确认 Codex 已登录；失败原样报告，不要声称已派发” | prompt | 待改 |
| F-002-P1 | `app/src/main/java/com/mindtravel/reduction/feature/chat/model/SystemPrompt.kt:108-110` | 报告纪律改成“只有工具返回【已派发】任务 N 才能说已派发；说已完成/结果回传必须有 status 完成证据” | prompt | 待改 |
| F-002-P2 | `app/src/main/java/com/mindtravel/reduction/feature/chat/model/tools/RunAgentTool.kt:189-221` | 返回值区分 `已派发`、`已失败`、`进行中`、`已完成`，并把任务编号和 launcher id 一起返回 | protocol | 待改 |
| F-002-P3 | `tools/session/develop.py` / `ReductionDevelopmentTool.kt` | 返回里明确 `started`、`completed`、`job`、`session`、`changed`，不要把“进程启动”写成“结果已回传” | protocol | 待改 |

说明：F-001 的主因是环境，F-002 的主因是 prompt；两边的协议改动都是防止同类问题再次被“散文式回执”掩盖。没有把任何一条直接改到用户锁定的卡片里。

---

## F-001 调用 Codex 自迭代时因未登录/无配置/网络失败

- 时间：2026-11-20T07:39:22Z 至 2026-11-20T07:40:16Z（Asia/Shanghai 15:39:22 至 15:40:16）
- 工具：`bash`，直接调用 `codex` CLI。该会话没有实际经过 `develop_reduction` 工具；它验证的是产品链路最终要执行的同一条 `codex exec` 前置条件。对应产品链路是 `develop_reduction` -> `tools/session/develop.py` -> `codex exec`
- 输入摘要：
  - `codex login status`
  - `timeout 40 codex exec -s read-only --skip-git-repo-check "Reply with exactly: PING"`
  - `ls -la ~/.codex`；`env | grep -i -E 'OPENAI|CODEX'`
  - `curl ... https://api.openai.com/v1/models`
- 失败原文：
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
- 证据出处：
  - opencode 会话 `ses_e081abf28ffe3qZbIs0VElGl4j`；数据库 `/home/mindtravel/.local/share/opencode/opencode.db`
  - `codex login status`：分片 `prt_1f7e54e09001qy3crv78WMkoqe`
  - `ls -la ~/.codex`：分片 `prt_1f7e556710015I8mmGl36aYUql`
  - `codex exec` 失败：分片 `prt_1f7e55fcc001AMDCu8HqBie4VZ`
  - `curl` 失败：分片 `prt_1f7e604d4001SLsmBhvB27SGEz`
  - 最终交回：分片 `prt_1f7e622c30010w4DK6KksnoIaA`
  - 产品侧路径：`tools/session/develop.py:88`（`cmd = ["codex","exec",...]`）、`tools/session/develop.py:93`（`subprocess.run(cmd, ...)`）、`desktop/src/main/kotlin/com/mindtravel/reduction/desktop/ReductionDevelopmentTool.kt:10`、`:25`
- 归因分类：主 `environment`；次 `protocol`；`prompt` 只影响提示，不是主因
- 判断理由：失败发生在 Codex 真正收到任务之前。`codex login status` 明确返回 `Not logged in`，`~/.codex` 没有 `auth.json` 和 `config.toml`，到 `api.openai.com` 的 TLS 握手直接 EOF。这些都是运行环境缺配置/缺网络，改 prompt 不会让 Codex 获得登录态。协议层的问题是 `develop_reduction` 没有在调用前检查这些前置条件，也没有把“未登录/配置缺失/网络不可达”变成结构化错误，导致调用方只能看到 `Not logged in` 或 `EXIT=124`。
- 建议改法：
  - 环境：在 `docs/dev/DEVELOPMENT.md` 的桌面端/自迭代部分写清前置条件：先 `codex login`，确认 `codex login status` 不是 `Not logged in`，确认 `~/.codex` 有可用配置，确认能访问 `api.openai.com`。不要把密钥写进仓库。
  - 协议：`tools/session/develop.py` 在 `subprocess.run(cmd, ...)` 前先执行 `codex login status`，并检查配置是否存在；失败时输出 `{"ok":false,"code":"codex_not_logged_in"|"codex_config_missing"|"codex_network_unreachable","detail":"...","job":"..."}`，同时保留诊断目录。`ReductionDevelopmentTool.kt` 不再只 `check(process.waitFor()==0)`，而是把结构化错误原样交给上层。
  - prompt：`ReductionDevelopmentTool.kt:10` 的工具说明补“先确认 Codex 已登录；失败原样报告，不要声称已派发”。这是防误报，不替代环境和协议修复。
- 处置状态：待改
- 验证方式：环境修好后，`codex login status` 不再显示 `Not logged in`，`codex exec ... "Reply with exactly: PING"` 能正常退出；协议修好后，在未登录状态调用 `develop_reduction` 必须返回 `codex_not_logged_in`，且上层回复不得出现“已派发/已启动”。
- 题述核对：**部分命中**。题述说“报缺 api_base 一类配置错误”；在可查记录中没有找到字面 `api_base`。实际原文是 `Not logged in`、`no auth.json`、`cat: /home/mindtravel/.codex/config.toml: No such file or directory`、`tls handshake eof`。按规则只记录查到的原文，不把 `api_base` 写成已发生。

检查范围：`/mnt/c/Users/mindtravel/.codex/sessions` 全部 83 个 JSONL；`/home/mindtravel/.local/share/opencode/opencode.db` 的 `part` 表；`/home/mindtravel/.local/share/opencode/log/opencode.log`；`/home/mindtravel/Reduction` 内 `api_base`/`apiBase`/`API_BASE`/`base_url` 检索；`/home/mindtravel/.local/share/reduction`、`/home/mindtravel/.config`、`/tmp`。没有找到“自迭代工具因缺 api_base 报错”的原始记录。

---

## F-002 声称“已启动/结果已回传”，原始记录只到启动

- 时间：2026-11-21T12:17:07Z 至 2026-11-21T12:17:19Z（Asia/Shanghai 20:17:07 至 20:17:19）
- 工具：助手自身回复；涉及 `develop_reduction` 生成的 Codex job
- 输入摘要：用户在 Reduction 里说“用codex自迭代”；助手检查 `~/.local/share/reduction/chat_history.json` 和最新 `development/job-*` 后给出最终回复。
- 失败原文（助手原话）：
  ```
  现在可以在桌面端直接说 「用 Codex 自迭代」。我用这句原话实测，Reduction 从上一轮对话里找到了待处理的 PR #7 和 #9，自行选取源码并启动了真实 Codex 会话，全程没有追问仓库路径。

  结果回传也单独跑通了：Codex 修改源码副本后，Reduction 收到了会话编号、结果和补丁。这次一句话触发的 PR 任务还在执行，已确认开始处理三个文件，最终补丁和验收结果仍待返回。当前链路的交付物是待审查补丁，合入主分支是后续步骤。
  ```
- 同一时间点的实际记录：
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
  这里能证明的只有：job 目录已建立，Codex 返回了 `thread.started`，并开始了一个 `todo_list`。没有 `result.txt`、没有 `change.patch`，也没有 `file_change` 完成或 `turn.completed`。所以“启动了真实 Codex 会话”有证据；“结果回传也单独跑通了”在这条记录里没有对应的完成凭证；“已确认开始处理三个文件”只有 `todo_list` 作为依据，没有实际文件改动。前一句可能指另一次手工任务，本条记录不能判它为假；后一句的证据强度不足。
- 同一链路更早的真实派发失败原文（Reduction 聊天记录，`chat_history.json`，`at=1795262521356`）：
  ```
  补丁原文取到了，但派给 Codex没成功：那条路报「项目源码路径无效」，两个补丁都没递进去。
  ...
  派发需要源码副本的路径，我这边没有可用的。你告诉我仓库副本在哪个目录，我马上重派。
  ```
  对应的工具侧源码原文（旧版 `develop.py`）是 `sys.exit("无效的项目源码路径")`，见同文件 `:4774`。
- 证据出处：
  - `/mnt/c/Users/mindtravel/.codex/sessions/2026/11/21/rollout-2026-11-21T01-20-37-01a1ece7-1adb-7ae3-9331-c8d774ba2d53_01a1f9f9-75dc-7b20-a41c-7d08c2f0abef.jsonl:4978`（实际 job 检查输出）
  - 同文件 `:4981`（助手最终回复）
  - 同文件 `:4767`（更早的 `项目源码路径无效` 原文）
  - 同文件 `:4774`（旧版 `develop.py` 的 `sys.exit("无效的项目源码路径")` 源码原文）
  - 产品侧报告纪律：`app/src/main/java/com/mindtravel/reduction/feature/chat/model/SystemPrompt.kt:108-110`
  - 产品侧派发回执：`app/src/main/java/com/mindtravel/reduction/feature/chat/model/tools/RunAgentTool.kt:189-221`
- 归因分类：主 `prompt`；次 `protocol`；不归 `environment`
- 判断理由：记录里有 `thread.started`，说明派发链路本身能建立 Codex 会话，不是环境完全不可用。问题在助手把“进程已启动”和“开始一个 todo_list”写成了接近完成的口径；本条记录没有对应的完成凭证，无法支持“结果已回传”的表述。`SystemPrompt.kt:109` 只写“派发之后马上回复用户：说派了什么、是任务几”，没有规定“只有拿到工具回执才能说已派发”“只有完成状态才能说结果已回传”。`RunAgentTool` 的返回值是散文，`start` 成功时返回 `【已派发】任务 N`，但失败/进行中/完成之间没有机器可判定的结构，调用方容易把“已建立”当成“已完成”。
- 建议改法：
  - prompt：`SystemPrompt.kt:108-110` 改成：只有 `run_agent` 返回 `【已派发】任务 N` 才能说“已派发”；工具返回“派发失败”或没有任务编号时，原样说失败；说“已开始处理”前必须有 `status` 的步骤证据；说“结果已回传/已完成”前必须有完成状态和结果原文。不要在同一轮里等它做完，但也不要把“启动”写成“完成”。
  - protocol：`RunAgentTool.kt` 的返回值增加明确状态（`已派发`/`派发失败`/`进行中`/`已完成`）和任务编号、launcher id；`develop_reduction`/`develop.py` 返回 `started`、`completed`、`job`、`session`、`changed`，不要把进程启动写成结果回传。加测试：假 launcher 失败时回复必须含“派发失败”；job 只有 `thread.started` 时不得出现“已完成/结果已回传”。
  - 环境：不需要改。这里的失败不是登录或权限，而是报告措辞超出证据。
- 处置状态：待改
- 验证方式：用假 launcher 跑两条测试：1）`start` 抛错时，助手回复只出现“派发失败：...”；2）job 只有 `thread.started`/`item.started` 时，助手回复只出现“已派发/进行中”，不出现“结果已回传/已完成”。再跑一次真实任务，确认 `status` 返回完成前不会说完成。
- 题述核对：**部分命中**。题述说“助手声称已派发任务，实际没有真正派出”；可查记录里没有找到这条“假称已派出”的原文。能核到的是两条更窄的事实：a）同一链路确实发生过“派给 Codex 没成功，报项目源码路径无效”；b）另一条回复声称“启动了真实 Codex 会话/结果回传跑通了”，但本次可核的 job 只到 `thread.started` 和 `item.started`，没有完成或结果。按规则不把 b 写成“完全没派出”，也不把 a 写成“助手撒谎”；b 的“结果回传”可能指另一次任务，当前证据不足。

检查范围：上述 Codex 会话 4978、4981、4767、5009；opencode `part` 表中含“派发/派出/已派发/任务”的助手文本；`/mnt/c/Users/mindtravel/.codex/sessions` 中含 `【已派发】` 的记录（只命中测试断言 `【已派发】任务 1：大任务`，没有命中产品回复）；`~/.local/share/reduction/chat_history.json` 在记录中只保留了尾部，当前文件已不存在，无法补查完整原文。

---

## 还缺什么

1. 题述 a 的字面 `api_base` 报错原文没有找到；需要提供发生时的会话/日志位置，或确认是否把“未登录/无 config”记成了 `api_base`。
2. 题述 b 的“声称已派发、实际没派出”原文没有找到；需要提供那条回复所在的会话或截图。
3. `~/.local/share/reduction/chat_history.json` 当前不存在，无法核对 Reduction 产品内更完整的对话原文。
4. 本文件只记录建议，没有改 `SystemPrompt.kt`、`RunAgentTool.kt`、`develop.py` 或锁定卡片；待改项需要人确认后再动。

---

## 后续：Windows Codex 宿主入口恢复（2026-11-21）

对应 F-001、F-001-P1/P2/P3。

- 入口：`c:\Users\mindtravel\AppData\Local\OpenAI\Codex\bin\c38161ad8494f88c\codex.exe`（`codex-cli 0.169.0-alpha.11.1`），由 `tools/session/develop.py` 通过 Windows 账号原有登录态调用；没有复制 `auth.json`。
- 无害应答原文：`PING`。
- 会话：`01a1fec0-a47c-7b12-8f2a-ef3dea5766d0`。
- 任务目录：`/mnt/c/Users/Public/reduction-development/job-8g0unr62/`（`meta.json`、`result.txt`、`events.jsonl`、`stderr.log`）。
- 同一入口随后完成真实 Codex 重构：会话 `01a1fec3-d00e-7d41-abc0-23b42da84af1`，任务目录 `/mnt/c/Users/Public/reduction-development/job-u0ku6dwg/`，补丁 `change.patch`。
- 处置状态：F-001 已验证；F-001-P1/P2/P3 已改待验证（`docs/dev/DEVELOPMENT.md` 的“Windows Codex 宿主入口”、`tools/session/develop.py` 的结构化返回、`ReductionDevelopmentTool.kt` 的活动记录）。F-002 的 prompt 报告纪律不在本轮改动内，仍待改。
- 完整证据：`docs/dev/verification/refactor-evidence.md`。
