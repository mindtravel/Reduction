# Reduction 任务执行与验收

外部插件通过同一版本化接口向选定角色请求模型推理、声明工具并回传结果。接口定义、请求示例及后端扩展见[模型 harness 协议 v1](model-harness-protocol.md)。

要核对某一阶段的模型实际拿到了哪些资料、能执行哪些操作，以及信息从哪一次交接开始丢失，见[阶段输入与权限规范](harness-loop-contract.md)和[问题与验收清单](harness-loop-cases.md)。

Android、原生 Windows 和 WSL 共用任务状态和对话逻辑。手机经配对通道使用已授权的电脑工作区。Chief 和 Staff 通过宿主工具目录执行节点；Codex 提供推理，不额外开放原生执行权限。节点的 shell 使用 Linux 或 WSL 的 Bash 与 Bubblewrap，桌面页面可以在浏览器中打开。安装 Linux 或 WSL 后端时，在仓库根目录运行 `bash platform/windows/install.sh`。脚本准备 CARD 渲染依赖、构建桌面分发、启动用户服务，并安装本机音频工具和文件读取器。

## 从原生 Windows 构建桌面版

在 Windows PowerShell 中进入仓库根目录。使用 Windows x64 JDK 17，将 `JAVA_HOME` 指向 JDK 安装目录，并让 `node.exe`、`npm.cmd` 和 Windows x64 Python 3.11 或更新版本可从 `PATH` 调用。Python 构建环境需要 beautifulsoup4、soupsieve、typing_extensions、Pillow 和 pypandoc_binary。Gradle 校验前端资源、编译共享内核和桌面代码，随后打包器生成完整的 Windows ZIP。

以下示例构建并安装内部版。版本号读取仓库的 `dev/release/version.properties`，输出使用本次新建的临时目录。

```powershell
$ErrorActionPreference = 'Stop'
./gradlew.bat :platform:windows:installDist
if ($LASTEXITCODE -ne 0) { throw 'Desktop build failed.' }
$windowsVersion = (Get-Content ./dev/release/version.properties | Where-Object { $_ -like 'versionName=*' }) -replace '^versionName=', ''
$windowsOutput = Join-Path $env:TEMP ('reduction-windows-' + [guid]::NewGuid().ToString('N'))
./dev/release/build-windows-package.ps1 -Version $windowsVersion -Channel internal -JavaRuntime $env:JAVA_HOME -OutputDir $windowsOutput
$windowsArchive = Join-Path $windowsOutput ("Reduction-Windows-x64-v" + $windowsVersion + ".zip")
$windowsExpanded = Join-Path $windowsOutput 'expanded'
Expand-Archive -LiteralPath $windowsArchive -DestinationPath $windowsExpanded
& (Join-Path $windowsExpanded 'install-package.ps1')
```

打包器默认读取 `platform/windows/build/install/reduction`，可用 `-Distribution` 指定另一份已构建的分发。`-CardPython`、`-CardNode` 可指定构建解释器，`-WebView2Package` 可指定已下载的 SDK 包。打包时核对 `platform/windows/webview2-sdk.lock`，编译桌宠，并将 Java、CARD 运行库和桌宠一起放入 ZIP。

解压后的顶层包含 `install-package.ps1`、`Install Reduction.cmd` 和 `bundle/`。安装器核验包清单后激活同一套资源，并在安装目录写入 `installation.json`。内部版默认安装到 `%LOCALAPPDATA%/Reduction-internal`，使用独立的数据目录。需要指定位置、端口和快捷方式时，向解压后的安装器传入 `-InstallDir`、`-DataHome`、`-BackendPort`、`-DesktopShortcut`、`-Startup` 或 `-GlobalKeys`。后三项取值为 `Enabled` 或 `Disabled`。安装完成后会启动后端和面板。[打包脚本](../../../dev/release/build-windows-package.ps1) · [安装入口](../../../platform/windows/install-package.ps1)

如果 Gradle 启动时报告 `Unable to establish loopback connection`，并且根异常位于 `UnixDomainSockets.connect0`，可以为当前构建选择一个现有、可写的短路径作为 JDK socket 目录。例如先创建 `D:\rd-sockets`，将 `-Djdk.net.unixdomain.tmpdir=D:/rd-sockets` 追加到当前 PowerShell 的 `JAVA_TOOL_OPTIONS` 后再运行 Gradle。

## 阶段一　资源和状态

`plugin/skill/` 保存角色、交接和团队约定，`plugin/skill/` 保存可复用的操作指南。资源构建、索引和共享规则位于 `plugin/skill/`。角色提示和技能由同一发布包加载，业务决策通过显式状态转移执行。账本的待办视图按业务原单聚合，重试、复核和补证保留各自的运行记录。

验收命令为 `node --test dev/checks/plugin/skill/prompt-pack.test.mjs` 和 Gradle 任务 `:plugin:skill:jvmTest`。修改 skill 后还应通过正式工具读取它，并回放它描述的账本或工作区操作。

## 阶段二　派发与恢复

有结果文件要求的原单在实际执行环境中核验目标可写性。宿主在任务结束后读取目标产物并计算摘要。只读报告、项目改动和结果文件各有对应的交付规则。复核交接包含交付版本和验收项。缺失的交接材料退回上游。

生产工单账本使用 SQLite。历史执行记录保留原身份，新工单按当前协议执行。补证和唤醒原验收者的动作具有关联的提交记录，重启可继续处理。

运行 `node --test dev/checks/integration/application/agent-contract-regression.test.mjs` 检查生产账本、监控、活动读取和证据重放。构建 `:platform:windows:installDist` 后运行 `node dev/checks/platform/windows/chief-dag.cjs`，验证 Assistant 派单、Chief 节点执行、交付与恢复。WSL 可运行 `python3 dev/checks/dev/fixtures/harness/test_artifact_launcher.py -v` 检查执行器沙箱。Android instrumentation 的 `ledger-store` 用例经过 Android SQLite 适配器。

## 阶段三　单一对话入口

Assistant 接收用户意图，通过 `send_request` 向工作区 Chief 交办，并用 `read_result` 读取汇报；宿主委派配置键仍为 `delegate_task`。Chief 负责派遣 Staff、保存节点交付和汇总结果。用户也可通过 @ 咨询指定 Chief。

旧的 `ask_review` 已下线。需要用户确认时，任务页的「待你回答」显示具体问题或交付结果。宿主把验收结论绑定到用户看到的交付版本。用户可以确认符合要求，也可以填写修改意见并在同一工单继续。

同一份代码服务 Android 和两个桌面宿主。桌面可在临时用户目录运行 `node dev/checks/platform/windows/desktop-assistant-smoke.mjs`，前置构建为 `:platform:windows:installDist`。测试用回环模型服务驱动语音转写后的正式提交入口，核对历史和验收状态。

### 写交接和语音提示

| 谁读这段话 | 写入的位置 | 内容 |
|---|---|---|
| 负责交付的 staff | `plugin/harness/agent-company/resources/prompts/handoff/dispatch.md` | 交付目标、可操作范围、需要核对的材料，以及完成或受阻时该把什么证据交回 |
| 复核者 | `plugin/harness/agent-company/resources/prompts/handoff/review.md` | 交付版本、原始标准、证据引用和缺口的接收方 |
| 汇总节点交付的 Chief | `plugin/harness/agent-company/resources/prompts/workflow/report.txt` | 汇总证据、交付结果和需要用户回答的问题 |
| 面向用户的 Assistant | `plugin/standard/chat/resources/prompts/workflow/assistant-dialogue.txt` | 总结交付、保留链接；已有资料可查时继续核对，只有答案会改变下一步时提问 |

DeepSeek 将 staff 的人工决策请求交回 orchestrator，再由 orchestrator 回到原会话联系用户。Reduction 采用相同的沟通边界，另用已展示的话轮和交付版本核验用户答复。[Staff 交接](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/prompts/handoff-worker.md) · [团队沟通规则](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/prompts/team/communication.md)
