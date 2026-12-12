# 宿主 Codex 与重构验收证据

中文 · [English](refactor-evidence.en.md)

记录 2026-11-21 这一轮“先恢复 Windows Codex 入口，再完成剩余重构”的直接证据。只放原文、路径和命令输出；判断放在最后。

以下保留当时实测的命令与结论；当前源码入口已迁移至 [dev/checks/shared/web/run.js](../../../../dev/checks/plugin/standard/ui/run.js)，此链接不表示重跑了下述历史检查。

## 一、Windows Codex 宿主入口与无害应答

既有成功记录（先查到的）：
- `desktop/src/main/kotlin/com/mindtravel/reduction/desktop/CodexSessionTool.kt:55` 用 `ProcessBuilder("codex.exe", "exec", ...)` 打开 Windows CLI 的只读会话。
- `/mnt/c/Users/mindtravel/.codex/sessions/2026/11/18/rollout-2026-11-18T12-25-31-01a1ece7-1adb-7ae3-9331-c8d774ba2d53.jsonl:4722` 的原话：
  `"onToolFinished ['start_codex_session', 49000, True, '{\"session_id\":\"01a1f820-b865-7c83-85fb-3d7efd35917c\",\"reply\":\"收到 Reduc..."`
- 同一文件 `:4724`：`Reduction 已通过新增的桌面工具 start_codex_session 新建了一个只读的 Windows Codex 会话，49 秒后收到实际回复：「收到 Reduction。」 会话编号为 01a1f820-b865-7c83-85fb-3d7efd35917c`。

本次实际入口与结果：
- 入口：`/mnt/c/Users/mindtravel/AppData/Local/OpenAI/Codex/bin/c38161ad8494f88c/codex.exe`（`codex-cli 0.169.0-alpha.11.1`）。
- 调用链：桌面端 `develop_reduction` → `tools/session/develop.py` → 上述 `codex.exe exec --json --sandbox workspace-write --cd <Windows 路径> ...`。Windows Codex 使用自己 `C:\Users\mindtravel\.codex` 里的登录态，没有复制凭据。
- 无害任务：`只回复一行 PING，不修改任何文件`。
- 结果目录：`/mnt/c/Users/Public/reduction-development/job-8g0unr62/`
- `meta.json`：
  ```json
  {"codex": "/mnt/c/Users/mindtravel/AppData/Local/OpenAI/Codex/bin/c38161ad8494f88c/codex.exe", "version": "codex-cli 0.169.0-alpha.11.1", "seconds": 12.9, "returncode": 0, "copied": 613, "mode": "tracked"}
  ```
- `result.txt`：`PING`
- `events.jsonl`：
  ```jsonl
  {"type":"thread.started","thread_id":"01a1fec0-a47c-7b12-8f2a-ef3dea5766d0"}
  {"type":"turn.started"}
  {"type":"item.completed","item":{"id":"item_0","type":"agent_message","text":"PING"}}
  {"type":"turn.completed","usage":{"input_tokens":29684,"cached_input_tokens":0,"cache_write_input_tokens":0,"output_tokens":5,"reasoning_output_tokens":0}}
  ```
- Windows 侧会话文件：`/mnt/c/Users/mindtravel/.codex/sessions/2026/11/21/rollout-2026-11-21T23-36-40-01a1fec0-a47c-7b12-8f2a-ef3dea5766d0.jsonl`
- `stderr.log` 原文（不影响本轮成功）：
  ```
  2026-11-21T15:36:40.477567Z ERROR codex_api::endpoint::responses_websocket: failed to connect to Responses WebSocket stage=Unknown
  2026-11-21T15:36:45.401786Z ERROR rmcp::transport::staff: staff quit with fatal: Transport channel closed, when Client(HttpRequest(HttpRequest("http/request failed: error sending request for url (https://chatgpt.com/backend-api/ps/mcp)")))
  ```

## 二、真实 Codex 完成的重构

- 会话：`01a1fec3-d00e-7d41-abc0-23b42da84af1`
- 任务卡：`/mnt/c/Users/Public/reduction-development/job-u0ku6dwg/task.txt`
- 结果：`/mnt/c/Users/Public/reduction-development/job-u0ku6dwg/result.txt`
- 补丁：`/mnt/c/Users/Public/reduction-development/job-u0ku6dwg/change.patch`
- Codex 自己报告的测试限制：Windows 侧找不到 `java`、`node`，访问 WSL 被拒绝；所以它在 Windows 上没有跑成 Gradle 和浏览器测试。这两项由 Linux 侧补跑，见下。

## 三、Linux 侧构建与测试

命令：

```bash
JAVA_HOME=/mnt/d/tools/jdk-17/usr/lib/jvm/java-17-openjdk-amd64 \
ANDROID_HOME=/mnt/d/android-sdk GRADLE_USER_HOME=/mnt/d/gradle-home \
/mnt/d/tools/gradle-8.9/bin/gradle --no-daemon --console=plain \
  -I /mnt/d/tools/reduction-init.gradle.kts \
  :app:testDebugUnitTest :app:lintDebug :desktop:installDist
```

输出：

```text
BUILD SUCCESSFUL in 3m 18s
39 actionable tasks: 14 executed, 25 up-to-date
0 errors, 6 warnings (2 warnings filtered by baseline lint-baseline.xml)
```

新增测试结果：

```text
TEST-com.mindtravel.reduction.hardware.pc.PcPublisherTest.xml   tests="3" failures="0" errors="0"
TEST-com.mindtravel.reduction.checks.application.feature.chat.model.tools.AgentActivityTest.xml tests="2" failures="0" errors="0"
```

前端聚焦交互检查：

```bash
cd tools/ui-preview
CHROME_PATH=/mnt/d/tools/chrome/chrome-linux64/chrome node refactor-check.mjs
```

```text
PASS {"speaking":true,"cardsPage":true,"openCard":true,"backToList":true,"backToSpeech":true,"shown":true,"ticking":true,"hiddenWhenDone":true}
```

## 四、手机发布桥接的端到端检查

在 Linux 侧用新构建的桌面服务起临时实例（`-Duser.home=/tmp/reduction-e2e-home`，端口 8781），电脑上的项目指向一个假仓库，`tools/release/publish.sh` 只打印阶段并退出 0。

- 发布日志：
  ```
  == 1.0.0 (1) -> 1.0.1 (2)
  == tests and lint
  == build
  == upload
  == live check
  published 1.0.1: a phone on 1.0.0 updates to it through the patch

  PUBLISH_EXIT 0
  ```
- 发布中 `/bridge/agentActivity`：
  ```json
  {"total":1,"kinds":[{"kind":"发布","count":1}],"runs":[{"number":"T1","kind":"发布","startedAt":1795276861301,"step":"构建","title":"发布手机版","write":true,"version":"1.0.1"}]}
  ```
- `/events` 里的进度事件依次出现“准备”“测试与 lint”“构建”“上传”“线上校验”“完成”，重复触发时出现 `"notice":"已有发布正在执行"`。
- 发布结束后 `/bridge/agentActivity` 为 `{"total":0,"kinds":[],"runs":[]}`。

## 五、界面截图

- `~/.reduction-result/refactor-progress.png`：卡片页的“重构进度”卡（79 改代码、80 验收，128 秒/45 秒）和底部输入框里的草稿“这段草稿在切页后还在”。

## 六、仍未证明的部分

- `node tools/ui-preview/run.js` 在本轮之后仍在“文件夹折叠”一段退出 1：当前的 `.card-folder` 点击打开的是文件夹选择菜单，不再是折叠开关；这一段断言早于这次交互改造。聚焦检查 `refactor-check.mjs` 通过，但它不覆盖文件夹树。
- 8780 上正在运行的桌面服务仍是旧进程。`desktop/build/install` 已更新，但要让 8780 加载新代码需要重启该服务；本轮没有从沙箱内重启宿主进程。
- 真实的 `tools/release/publish.sh` 没有执行；端到端检查用的是同样的启动、轮询和进度事件，但发布目标和签名包没有动。
