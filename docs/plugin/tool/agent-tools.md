# 角色与工具

助手和人对话，把意图交给负责的工作区，并按用户的语境解释或转发交付。工作区 Chief 负责规划、拆单、调度和验收。Staff（员工）执行 Chief 分配的具体工作。用户可通过 @ 咨询工作区 Chief，执行请求经 Assistant 进入工作区。

角色清单中，`assistant` 是助手的存储键，`chief` 对应工作区负责人，`staff` 对应其管理的文本执行员工。助手的提示词在「提示词/工作流/assistant」中维护。

Assistant、Chief 和 Staff 共用 `search_cards(query, offset)` 与 `read_card(card_ref)`，从当前用户卡库查询元数据并按 ID 读取正文。Assistant 的查读独立于工作区委派，@Chief 咨询、Chief 规划与终审、工作区执行节点均可使用。已有卡片的写入和交付按查询所得 ID 绑定。卡片库的创建、编辑、移动、删除、恢复与导入写入由宿主限定在 `personal` 的 Chief 和 Staff，并继续核对具体目标卡和已授权动作。项目文件权限由各工作区配置决定。

| 角色 | tools.json 角色 | 发行版默认能力 | 实际入口与可用资料 |
| --- | --- | --- | --- |
| 对话助手 Assistant | `assistant` | `delegate_task` | 这是宿主委派通道的配置键。对话模型使用 `send_request(chief, message)` 交需求；跨区制卡可用 `use_reply` 选取已交付的汇报，宿主装入有版本的原文、`read_result(reply_ref)` 看结果、`read_card(card_ref)` 读指定卡片。Assistant 总结 Chief 回复，并带回原交付链接和待回答的问题。 |
| 工作区 Chief | `chief` | `web_search` | 规划时通过 `submit_plan` 提交分工。计划可显式指定执行角色；未指定时单节点由 Chief 使用工作区工具执行，多节点由 Staff 执行，Chief 通过 `submit_report` 交付结果。出现可分页的资料时提供 `read_material`。宿主校验依赖、调度和保存结果。可按引用分页读取本工作区的交接、选定附件、关联报告和任务日志。规划时还可查询当前绑定内的历史汇报。 |
| Staff（员工） | `staff` | `web_search`、`github_repository`、`calculator`、`arxiv_pdf`、`alphaxiv_discover` | 工作区文件工具为 `read` 和 `shell`。`read` 可按引用读取已授权目录、文本和 PDF 页。`shell` 在授权范围内运行命令，并可写入当前工单的工作目录。其余工具按设置启用。 |
| Windows API Staff | `windowsApiStaff` | `powershell`、`zhihu_cli` | API 请求只包含此角色允许的函数。PowerShell 命令使用本次执行的 Windows 权限配置；知乎查询通过 CLI 适配器执行。两项可以独立开关。 |
| Windows 原生 Codex Staff | `windowsCodexStaff` | `zhihu_cli` | 启用时，宿主为这次子任务注册知乎 MCP，服务端按分配到的配置提供工具。Codex 自带的执行能力受其权限配置控制。 |
| 个人工作区的专用 Staff | `personal` | `card`、`arxiv_pdf`、`alphaxiv_discover`、`read_selected_materials`、`organize_cards` | 个人工作区继承公共工具，另按授权注册卡片编辑、资料快照读取和整理预览。显式选择工具和模型调用共用 Staff 工具目录。`arxiv_pdf` 获取固定版本的论文原件，`read` 按来源授权返回原页图或文字。卡片工具用 `comment` 写批注，`quote` 定位原文，`pdf` 与 `page` 定位 PDF 版本和页码。宿主记录已读页的来源和 PDF 哈希。alphaXiv 检索由模型准备关键词，再由宿主调用 MCP。选取应用资料须由用户指定，普通 personal 节点可直接用卡片工具编辑。段落预览技能使用先预览、再逐卡应用的流程。 |

桌面主进程在启动时读取本机策略。Windows Staff 子进程沿用宿主绑定的配置；原生知乎 MCP 在服务启动时再次核对工具授权。Linux 与 WSL 的既有执行器按各自的沙箱和技能配置启动。需要检索论文时，用户或 Assistant 在交办时选择个人工作区的研究技能。

旧版 Windows Staff 按工单绑定的工作区、子目录权限、任务输入和结果目录生成权限配置。启动前的 PowerShell 预检要求工单控制目录同时拒绝读取和写入。无法验证隔离时，旧任务记录的失败原因可为 `WORKSPACE_ISOLATION_UNAVAILABLE`。旧执行器现在负责查询和停止历史任务，新任务通过工作区工单交办。更改目录授权时，宿主按新的目录绑定和读写权限复核仍在运行的旧任务，先向失去授权的任务发出停止请求，再保存设置。[旧执行器入口](../../../platform/windows/platform-src/WindowsAgentLauncher.kt#L50) · [授权变更处理](../../../platform/windows/platform-src/WindowsRunGrants.kt#L19) · [Codex 权限文档](https://developers.openai.com/codex/permissions)

知乎 CLI 的 `status` 检查本机版本。查询时可读热榜、站内或全网搜索结果、直答及问题下的回答摘要，引用时保留原始链接。读取本人创作、关注或收藏需要账户授权，且应由用户明确提出。

在设置中绑定项目目录，再在宿主的 `workflow/workspaces.json` 配置该项目。例如 `{"personal":{"profile":"personal","card":["read","deliver","export","edit"]},"research":{"card":["read"],"cardNames":["论文/资料"],"denyTools":["web_search"]}}`。项目目录的读写和卡库动作独立授权。`cardNames` 填卡片全名时只开放点名对象，省略表示授权覆盖整库。`denyTools` 可关闭本工作区的普通工具和插件。每个已绑定项目都可读自己的任务索引。发行模板默认为空对象。在对话里把 arXiv 编号告诉 Assistant，并说明需要原文 PDF。Assistant 将请求交给个人工作区。不带版次的编号先查官方摘要页的提交历史，冻结版次后再下载。在桌面打开原工单即可查看论文的官方来源、下载经 SHA-256 核对的本地原件，或确认保存为卡片。手机任务页可查看来源与保存状态，卡片附件沿用双向同步。历史回执缺失版次时保留原记录。

在桌面「设置 → 研究插件 → alphaXiv」保存 API Key 后即可使用，已暂停的检索可继续原工单。密钥保存在本机配置目录的 `integrations.json`。邮件 API、SMTP、微信 Webhook 与知乎内容源在「设置 → 高级设置 → 本机 API 连接」编辑；已保存凭据只显示有无，更换目的地址或账户时须重新指定对应凭据。Mika 桌面网络模式在此保存地址和令牌文件路径，清除后恢复 USB。保存、替换或清除凭据后，工具读取同一份本机设置。设置页仅回显配置状态。在对话中向 Assistant 提供可对外检索的问题，并指定使用 alphaXiv。Chief 使用 `workflow/skills/alphaxiv-research/SKILL.md` 准备检索词，Staff 交回候选论文。服务端按工作区和角色清单检查权限。认证失败的工单可在配置完成后原单继续。[alphaXiv 官方 MCP 文档](https://www.alphaxiv.org/docs/mcp)

个人工作区可处理已授权的卡片正文、单条待办事项、单次会话日志或该会话的模型回放。待办使用跨设备稳定标识选取，交办时保存正文、到期日和完成状态。回放目录直接按会话归集已保存的模型轮次，按开始时间读取。回放包含当时发给模型的上下文。重复提交同一目标和相同版本的资料可复用原回执。更改待办正文或附件内容后重新交办，会按新的资料快照执行。宿主在交办时冻结选区，将文本快照存入用户数据目录，用 SHA-256 核对，在角色请求原文时按字符分页。Assistant 可转交用户点名的卡片或本轮日志，不能借此浏览私人资料目录。学术检索和原文下载使用独立的入参。

直接交办项目文件时，Chief 按交付目标、交接要求和附件快照识别同一次工作。使用相同文件再次交办会返回已有进度或交付。更新文件后重新交办，会用新内容执行。原请求因断线重发时，仍返回第一次交办的回执。

当前手机使用已核验主机身份的 SSH 连接。桌面「手机委派授权」可签发五分钟有效的一次性连接码，供手机配对个人库并取得助手权限。对于已配对个人库的手机，电脑也可直接授权或撤销助手访问。换到同一配对库的受限中转账号后，工作区控制仍使用这份授权。个人资料和控制请求分别经 `/personal/exchange`、`/control/exchange` 传送，各自使用独立的密文协议。两端及公网中转适配器均须升级。旧版 `/sync` 返回 426。首次扫码连接的目标流程和验收条件见[工作区 Chief 的执行与记忆](../../platform/windows/chief/workspace-chief.md)。

助手交办后等这一批工具调用结束，就能接下一轮对话。Chief 保存交付或待用户决定的问题时，将主机消息一同写入任务记录。桌面宿主会唤醒助手接收，已配对手机在同步时收取，离线后重连可补收未送达消息。手机发起新的委派需要连接主机。与旧版主机配对时沿用双方支持的旧收取方式。

用户向 Assistant 说明需求，Assistant 把需求和限制转给 Chief。工单的创建、继续、停止和验收由工作区及宿主管理。人工反馈和测试回执单独登记。任务页保留待答问题与交付验收记录。

在对话框开头输入 @，从已绑定的工作区中选择 Chief，再写问题。任务页也可点工作区的 @ 入口。被点名的 Chief 根据本工作区的任务和近期汇报作答，保留本次会话内同一绑定的最近四轮问答。此模式的模型请求没有工具。回到普通对话即可向 Assistant 提出执行请求。 如果 Chief 在答复末尾向用户提问，问题按原工作区保存到待答列表。从手机发起的提问通过已配对的电脑同步；手机重启或同步回执丢失后会继续发送。宿主核对原绑定，用户答复仍由该 Chief 接收。

## 工作区卡片命令

以下 Bash 属于工作区节点。普通 Assistant 的点名读卡与委派目前一同注册；独立本地读卡和只处理授权文本的部分 Bash 见[目标能力表与验收条件](../harness/harness-loop-contract.md)。

具备工作区访问权限的节点可通过 `shell(command)` 运行 Bash，`denyTools` 可以停用该入口。已授权使用卡片时，临时环境还提供 `reduction card`。命令读取本节点的授权卡库；移动和删除会先读取当前卡片身份、路径和版本，再提交给同一个卡片工具。恢复使用该次删除返回的 `trashId` 或完整 JSON 回执。

```bash
reduction card read '资料/论文'
printf '%s' '正文' | reduction card create '草稿/论文'
printf '%s' '修订后的正文' | reduction card edit '草稿/论文'
reduction card move '草稿/论文' --to '归档/论文'
receipt=$(reduction card delete '归档/论文')
reduction card restore "$receipt"
```

Linux 或 Windows 的 WSL 发行版需要未提权用户、可用的 systemd 用户会话和 cgroup v2 的进程数/内存控制器、Bubblewrap、Bash 及 Python 3。每次调用最多运行 30 秒。宿主核对随单项目文本的 SHA-256，在只读 `/workspace` 保留原相对路径。例如可运行 `bash dev/checks/plugin/standard/cards/format/check.sh` 或 `python3 dev/checks/plugin/standard/cards/format/check.py`；需要写测试产物时，可在 `/tmp` 创建副本。写入随进程退出丢弃。卡片命令通过本次运行专用管道调用宿主。只有卡片工具实际提交的操作可以写入卡片回执。

## Chief 如何汇报

personal 交付卡片时附上卡片链接。Assistant 可以把已读的结果随下一条需求交给另一个 Chief。

工作区以 `card` 的 `do.action` 区分整卡的 `card.move`、`card.delete`、`card.restore` 与卡内的 `block.move`。整卡移动、改名和删除使用读取源卡所得的 `lifecycleRevision`。恢复使用原删除回执的 `trashId`。规划时 `kind: card_action` 记录原路径和动作，移动还需目标路径。宿主把卡 ID、前后版本、路径及稳定操作编号写入动作回执。同一节点以同一版本重试可以取回已经提交的结果。

成功制作或修改的卡片会随交付登记。已有卡片可以用 `do.deliver` 单独交付。规划项 `kind: card` 可指定 `card.deliver` 或 `card.write`。跨工作区制作卡片时，先在原区完成文本调查，再由 Assistant 选定冻结汇报交给获授权的工作区。已确认的整理结果和已入卡的论文也进入清单。Assistant 从 Chief 回复中取得可打开的卡片链接。任务详情可点卡名打开正文。

Chief 按工作区领取工单，自行规划 DAG、派遣 Staff、保存节点交付，再向 Assistant 发布汇报。规划时可以按需翻阅同一绑定工作区的汇报目录及历史正文，Staff 收到本单、明确关联的交付和直接依赖的结果。暂停、中止及完成都会生成不可变的 Markdown 修订。汇报记录用户原意、交付目标、验收条件、依据、每个节点的职责与依赖、尝试次数、交付内容以及待解决的问题。历史任务只能回填已有记录。工作区概览和完整汇报的 Markdown 副本保存在用户数据目录的 `workspace-chiefs/reports` 下。

Assistant 用 `read_result` 查看某个 Chief 的回复目录，或按回复引用读取正文。长回复返回续读引用，由宿主管理版本、页码和收件记录。

## Staff 交付核对

Chief 为新节点声明具名交付项。文字输出、卡片版本、固定版次的 PDF 和整理预览分别核对。工具调用日志保留工具名、节点、执行次数、时间、参数指纹、状态和回执引用。Staff 调用的操作说明由宿主生成。任务详情可展开工具记录和交付进度；缺少产物时，已完成部分可以打开，恢复时只向 Staff 提供缺项和先前回执。任务结束前的报告可追加原计划遗漏的交付项。历史完成记录保留当时状态。

## 新工具接入

Staff 工具以稳定名称、说明和参数结构声明 `ToolSpec`，通过 `WorkspaceTools` 注册实现、来源和启用条件，供 Chief 和 Staff 共同调用。内置实现使用 `builtin`，插件使用提供方标识，例如 `alphaxiv`。直接实现 `ChatTool` 或用 JSON 参数回调注册均可。涉及新权限时，在角色支持清单和发行策略中声明，宿主在列出工具及调用时核对范围。凭据、取消信号和资料快照由宿主提供。

模型和界面最终都按同一名称、参数调用。普通模型任务可以在一个任务中组合查询、下载和交付。显式选择的操作保存为 `toolCall`，重启后由同一目录解析。文件返回编号、来源和校验值，确认型操作返回预览回执。工具不得自行将整个任务标为完成。

## 配置与记录

发行默认设置统一维护在 `dev/release/config/settings.json`。Android 和桌面从安装包资源经同一个 Kotlin 解码器加载。网页默认模块由 `node dev/build/release-settings.mjs` 生成，两个平台构建时都会核对其内容。各实例的设置、目录授权和用户数据独立保存。

在「设置 → 角色模型」分别选择 助手、工作区 Chief 和 Staff（员工）的插件、API 地址、模型 ID 和密钥。同一插件和同一地址也可以为每个角色保存不同模型或密钥。升级会用原有选择和已保存的 API 参数初始化各角色。Assistant 的补充提示词选中版本随角色保存，切换模型会继续使用同一版本。

安装时从 `runtime/permissions/resources/workflow/` 的工具与工作区规则、`plugin/skill/prompt-pack.json/` 的内置提示词初始化用户配置目录下的 `workflow/`。角色工具清单在 `tools.json`，角色提示词在 `prompts/`。本机与远程执行器共用角色提示词及 `staff-skills.txt` 的技能目录说明，宿主将 `{{catalog}}` 替换为本次目录位置。Windows 执行器按任务声明检查工具、设备和产物目录的访问权限。重启加载配置。修改工具清单可以收窄代码允许的能力。越权工具名、重复项和未知角色在加载时被拒绝。模型 API 设置和工作区绑定使用设备的设置存储。卡片、原件、工单、日志归数据目录。

## 对照上游的安全回归

- 规划任务在执行器侧获得只读目录。Linux 上可运行 `python3 dev/checks/dev/fixtures/harness/runtime_isolation.py`，分别核对 OpenCode 和 Claude 的实际挂载标志。[上游只读规划改动](https://github.com/mindtravel/Reduction/pull/7)
- 用户停止回复后，同一取消信号传到 HTTP 或配对通道，并在重试和每次工具执行前检查。JVM 单测覆盖取消网络请求、停止前已生成的工具请求和取消后再次进入模型的情形。[上游取消改动](https://github.com/mindtravel/Reduction/pull/8)
- 桌面服务在处理页面、事件流、同步和命令前校验本地 Host、端口及浏览器 Origin。普通本地请求和配对中转都经过同一入口。[上游来源校验](https://github.com/mindtravel/Reduction/pull/12)
- 子任务的可写缓存位于本次运行目录。模型配置经标准输入交给启动器，WSL 的变更统计在只读隔离进程中完成。上述 Linux 回归同时验证复用离线依赖、宿主缓存保持原样和正常 Git 修改的统计。[上游执行隔离改动](https://github.com/mindtravel/Reduction/pull/13)

## 变更验收

1. 静态检查拒绝丢失角色、未知工具、错放的运行数据和包含机器私有路径的发行配置。
2. `node dev/checks/plugin/skill/check-role-docs.mjs` 对照发行工具清单检查上表的角色与能力名。Kotlin 的角色类型与能力白名单在发出模型请求之前校验。维护者应比较真实请求的工具描述，不能只看 UI 名称。
3. 在隔离目录运行 `node dev/checks/platform/windows/chief-dag.cjs`，验证跨工作区边界、重复投递、恢复、禁用直接工具及结果回执。
4. 由独立人员审核权限面、测试证据和回退方式。GitHub 的 review 保留审核人、提交版本和结论。仓库管理员可在 Settings → Rules → Rulesets 导入 `.github/rulesets/review.json`。启用后，默认分支要求安卓和两种桌面主机检查通过、最近推送经他人批准、审核讨论已解决。更新代码后旧批准失效。

工作区授权同时约束执行节点上的 Chief 和 Staff。`card` 的读、交付、导出与编辑动作可按卡名授权。编辑沿用卡片版本检查，导入还会校验源文件。`organize_cards` 生成预览，用户确认时再检查目标卡片写权限。Assistant 通过 `read_card` 读取点名或交付的卡片。

Assistant 用 `read_card` 读取用户点名或 Chief 交付的卡片现有正文。交付时的版本快照仍由宿主保存。

## 协同编辑提示词

打开「卡片 → 提示词 → 目录」。当前工作流的正式卡位于「提示词/工作流」，Harness 片段位于「提示词/Harness」，运行时技能位于「提示词/技能」。保存后，下次请求会读取对应的卡片正文。另一台设备完成卡片同步并升级后也可使用。角色工具权限由配置与宿主校验。

升级时，如果只有旧版「提示词/工作流/super」，程序把正文、用途和锁定状态复制到「提示词/工作流/assistant」。两张都存在时保留现用卡的内容。旧卡只保留作原件。删除现用卡后读取本机 `assistant.txt`，删除记录随卡片同步。

本机 `assistant.txt` 缺失或仍是随包默认时，升级会把用户改过的 `super.txt` 原文复制过去。两份配置都已编辑时采用 `assistant.txt`。迁移完成后，恢复或删除 `assistant.txt` 会重新采用随包默认。

用户维护正式卡的正文。Agent 可在「提示词/草稿」新建一张卡，后续修改由用户接手。「提示词/项目技能」的两份资料是独立项目文件的可编辑参考副本。

Assistant 的交互说明使用「提示词/工作流/assistant-dialogue」。角色正文和可选补充提示词按原顺序读取。
