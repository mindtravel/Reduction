# 工具授权与能力配置重构

用户让 Chief 查资料、安排 Staff 操作工作区时，工具能否使用应由当前执行身份、工作区授权和本次配置共同决定。更换模型不应把语音密钥带到搜索服务；运行中撤权或换配置，也不能让旧尝试悄悄换一套工具继续执行。本方案把声明、授权、服务绑定和实际回执收敛到同一条调用链。

本页是用户要求的目标设计，供测试和 DeepSeek 实施共同使用，尚不表示生产迁移已经完成。优先完成角色检查和凭据隔离，再迁移全部入口、拆分 ChiefOffice、整理插件页面和接入 GPT Realtime。服务能力见[服务与凭据](../model/service-capabilities.md)，三页界面见[插件页面](../standard/settings/plugin-pages.md)，实时语音沿用 [Windows 首版方案](../standard/voice/gpt-realtime.md)。

## 工作区工具与执行架构

桌面从同一份已安装工具清单为 SuperAgent 和 Legacy 创建工作区目录。每个角色的每轮模型请求都带有业务工具的完整参数。派工、等待和结束任务使用各自的编排工具。工具调用时，宿主重新核对当前工作区授权、配置、凭据和参数。模型能看到工具名，也能从拒绝回执得知调用失败的原因。

运行 `bash gradlew :verifyAgentToolIndependence` 可检查生产源码及每个模块实际解析的编译和运行依赖。`:verifyPluginBoundaries` 还会扫描编译后的类。`:dev:checks:integration:desktop-windows:runWorkspacePreviewParity` 启动桌面分发包，在隔离的两套预览资料中通过聊天输入框提交同一条 Orca 调查，读取官方 DeepSeek 的逐轮 HTTP 工具声明，并比对原对话交付和工作区文件。联网凭据及模型选择沿用[真实模型验收配置](../../dev/release-workflow.md)。

同一工作区切换执行架构后，每次模型请求都从当前工具目录生成声明。TW01 建立工作区授权和工具上下文，TW02 生成模型请求并核对完整工具名与参数，TW03 执行调用时复核工作区权限、设置和工单是否仍有效，TW04 保存输出与执行回执。调用失败时保留错误和原工单标识。论文版本、选中资料快照、卡片写入与 Shell 路径检查由各工具持有；工单传入本轮资源和回执接口。

## 已核实的问题与保留的保护

2026-11-30 核对当前工作树：[WorkspaceTools](../../../plugin/tool/workspace/src/workspace/WorkspaceTools.kt) 没有执行 actor，授权依赖工作区和 enabled 闭包；[ChiefOffice](../../../plugin/harness/legacy/host/src/chief/ChiefOffice.kt) 的基础工具注册固定使用 STAFF 策略，节点 actor 主要用于模型端点、审计和部分专属守卫。同一个 catalog 被用于 Chief 与 Staff 节点，角色策略没有贯穿通用执行入口。

现有工作区实时撤权、卡片资源授权、账本 actor 和 shell 专属检查仍然存在，不能把这一缺口描述成“全部工作区权限均可绕过”。迁移必须保留这些保护，并把它们纳入统一决策。

另一项需要纠正：[ChiefResponseTools](../../../plugin/harness/legacy/host/src/chief/ChiefResponseTools.kt) 虽然拼接多组声明，模型响应收集器和 [ToolCallValidation](../../../runtime/api/src/model/ToolCallValidation.kt) 已在模型入口检查重名、未声明调用等问题。这里要前置并统一组合校验，不能把已存在的保护写成缺失，也不能删除原来“整批 schema 合法后才执行”的回归。

已确认的配置问题是 WebSearchTool 捕获旧 apiKey；注册时快照与执行时 settings() 比较密钥，配置变化表现为工具消失或通用 permission 拒绝。ModelGraph 固定组装 DeepSeek 搜索与语音网关，GitHub 工具还共用 webSearchEnabled。空搜索结果在 ToolExecution 与 Staff 审计中的成功/失败判断也不一致。

## 一条声明与执行路径

```mermaid
flowchart TB
  Definitions[各工具模块拥有规范定义] ==> Manifest[完整 ToolManifest 集合]
  Principal[宿主执行身份与配置快照] ==> Context[不可变 ToolAccessContext]
  Manifest ==> Registry[同一个 ToolRegistry]
  Context ==> Registry
  Registry ==> Model[按上下文投影模型声明]
  Model ==> Call[完整工具调用]
  Call ==> Authorize[角色 授权 修订 参数核验]
  Current[当前撤权与配置代次] --> Authorize
  Authorize ==> Execute[受控副作用入口]
  Execute --> Service[独立服务或宿主能力]
  Service ==> Receipt[真实结果与统一审计]
  Authorize -. 拒绝且无副作用 .-> Receipt
```

沿用并改造 [ToolRegistry](../../../app/assembly/src/tools/ToolRegistry.kt)，不另建长期并存的第六套运行时权限表。ToolSpec 继续承担模型声明和 schema 投影；工具定义模块拥有一份规范元数据，其他配置、声明和界面都是派生消费者。

已有[搜索分层设计](../tool/search.md)及其协议回归是本方案的先行子集，应复用其绑定、租约和真实请求测试。搜索解析器中的角色/阶段上限最终也必须由统一 Manifest 派生，不能在旧支持表之外再长期维护一份 DEFAULT_PHASES。短状态编号须连同文档、状态机和版本引用，避免不同文档中的 SC 编号被误认为同一条边。

### ToolManifest 的边界

每份规范定义至少包含：稳定 toolId、原 ToolSpec 输入 schema、支持的 actor、所需执行环境/资源范围、能力和凭据作用域、provider binding key、effect、审计 profile、可信来源和定义修订。它描述工具能做什么，不自行授予用户权限。

- 内置工具由所属模块提供定义，复用已有描述与参数，不改用户定稿的提示词卡片。
- 外部包的声明是请求的能力；宿主验证来源、名称和用户批准范围后生成规范定义。包内自称 official、chief 或 read-only 不能提升权限。
- 一个 web_search 定义可以绑定不同 SearchService provider；不能为每个 provider 注册一个同名 web_search 再靠覆盖顺序选择。
- Card 等按参数决定效果的工具使用可测试的纯 effect 描述器，保留 WorkspaceCardPolicy 的资源判定。无法确定效果时保守要求核对，不默认当作只读。
- 合并内置、插件、资料读取、卡片、管理和阶段提交工具时，一次性检查完整名称集合和 schema；冲突使本次 catalog 创建失败，不发布半套新集合。

`WorkflowRole.supported` 与 workflow/tools.json 不再各自维护一套工具真值。规范支持范围从 Manifest 派生；用户配置只能在其上收窄。迁移期旧文件作为受限导入格式，完成对照后停止双写，不留下两个可以互相覆盖的权限决定。

### 执行身份不能由模型自报

当前 WorkflowRole 混合了 actor、WINDOWS_API/WINDOWS_CODEX 执行环境以及 PERSONAL 资源组。新上下文分别表达这三类概念：实际 actor 是 Assistant、Chief 或 Staff；执行环境和个人库访问是额外条件，不能用 PERSONAL 或某个 backend 名称伪装为更高权限的 actor。

上下文由宿主根据已验证的工单、节点和尝试记录创建，至少绑定 library/workspace、actor、stage、attemptId、generation、授权修订、catalog 修订和相关配置快照。模型参数、工具结果或远端 provider 消息中的 role/workspace 字段不能覆盖它。缺失或无法核对身份时明确拒绝，不默认 STAFF。

绑定时还须核对上下文与宿主实际尝试记录的 actor、stage 和资源身份一致。不能由调用者挑一个 role、绑定旧 catalog 就获得该角色权限；ChiefOffice、模型请求和 Registry 必须引用同一次宿主尝试。测试既检查 Registry 本身，也检查真实 Chief 阶段、Chief/Staff 节点与配对咨询入口的传递。

默认矩阵要显式写入规范定义并用正反例验证：

| 类别 | 角色与范围规则 |
| --- | --- |
| 搜索、公开仓库读取、计算等研究工具 | 可显式支持 Assistant/Chief/Staff；还须具备对应能力配置和本次授权，不因模型品牌自动开通 |
| Chief 的计划、汇报、监督和管理表单 | 仅允许对应 Chief stage 和有效工单身份；Staff 请求同名工具不能执行 |
| 工作区读取、文件操作、命令与卡片动作 | 保留现有合法执行节点，但逐项声明 actor、执行环境及资源授权；Chief 单节点直接执行不是默认冒充 STAFF 的理由 |
| 个人库访问 | 必须匹配当前库、来源引用和个人资料授权；PERSONAL 不能成为绕过 workspace/actor 的替代身份 |
| native/CLI 或 provider 自带工具 | 明确实际执行边界。可走宿主桥的注册工具仍按次进入 Registry；不可观察的远端内部操作不得伪造为宿主逐次授权回执 |

不把这次重构实现成“Chief 全部禁用”或“Chief 继承所有 Staff 工具”。新增或改变一项角色能力必须有 Manifest 变更、授权正反例和可核对的声明投影。非工作区调用使用明确的个人/公共能力授权范围，不能把缺少 workspaceGrant 解释成全权限。

搜索首版按先行规范显式支持获准的 Chief 阶段和 Staff 执行；Assistant 的现有委派职责不因重构自动扩大。旧用户策略的迁移保留可确认的有效限制，新能力须明确启用，不能把更换 schema 当作新增授权。

### 不可变快照与实时撤权

每个工单固定相关配置快照，每次尝试有独立身份和代次。快照包含实际依赖的模型/服务绑定、定义和策略修订；秘密只保存引用与版本，不保存原文或靠密钥字符串相等判断配置是否变化。与本任务无关的外观设置不应无条件中断工具调用。

不可变不代表忽略实时撤权。`authorize(context, call)` 核对当前宿主授权与配置代次；快照失效时返回明确原因，取消旧尝试，等待原资源退出后由宿主显式创建新尝试和 catalog。A→B→A 的设置或凭据变化也必须被修订号识别，不能因最终字符串相同而恢复旧授权。

旧 catalog 在生命周期内保持相同的声明与拒绝解释，不因每次读取执行任意 enabled 闭包而变化。初始未配置的工具应有明确 readiness 原因；恢复授权或补齐配置后使用新尝试，不能使旧对象自行获得新增权限。

## 尝试生命周期状态机

```mermaid
stateDiagram-v2
  state "待创建尝试" as Initial
  state "快照与目录已绑定" as Bound
  state "模型与工具轮次运行中" as Active
  state "创建被拒绝" as Rejected
  state "上下文已失效" as Invalidated
  state "正在取消并排空" as Closing
  state "资源退出未确认" as Unreleased
  state "尝试已关闭" as Closed
  [*] --> Initial
  Initial --> Bound: TA01 验证身份并绑定完整快照
  Initial --> Rejected: TA02 定义冲突或上下文无效
  Bound --> Active: TA03 按绑定目录发起模型请求
  Bound --> Invalidated: TA04 请求前修订已变化
  Active --> Invalidated: TA05 撤权配置变化或库切换
  Active --> Closing: TA06 完成或用户取消
  Invalidated --> Closing: TA07 禁止新副作用并保留实际结果
  Closing --> Closed: TA08 自有资源实际退出
  Closing --> Unreleased: TA09 退出超时或证据未知
  Unreleased --> Closing: TA10 沿原身份继续清理
  Closed --> Initial: TA11 宿主明确创建新代次
  Rejected --> [*]
```

TA05 不能回滚已经发生的外部动作，也不能在重建 catalog 时自动重做写操作。已有真实成功回执继续归原操作；执行结果未知时沿既有账本和 reconciliation 流程处理。关闭未确认时，不把同一资源交给后继尝试。

### Legacy 工单中的模型轮次

规划、监督和汇报使用与节点相同的业务工具目录。主管在首轮规划时尚无 DAG 节点，宿主在同一工单数据库的 `workspace_tool_turn` 表记录阶段、角色、工单 epoch 和尝试次数。每次实际调用继续进入 `workspace_call`。节点调用仍以正在运行的真实节点和尝试为准。

| 边 | 起点和事件 | 结果与证据 |
| --- | --- | --- |
| LT01 | 运行中的工单进入模型阶段 | 在事务中取得本阶段尝试，模型收到完整业务参数和本阶段编排表单。 |
| LT02 | 模型请求业务工具 | 对照当前工作区、设置、凭据及调用者授权。拒绝写入失败回执，实际业务端口调用次数为零。 |
| LT03 | 已授权的工具准备提交 | 同一事务复核工单 epoch、阶段或节点、尝试和角色。已确认的写入使用已有回执，未知结果继续要求核对。 |
| LT04 | 阶段返回、失败或取消 | 以本次 epoch 与尝试释放阶段。迟到的提交不能占用下一次尝试。 |

`WorkspaceToolAccessTest` 读取真实模型请求中的函数名与参数，并核对持久回执和下一轮模型收到的计算结果。`ChiefToolCompositionTest` 在模型调用前验证编排名称冲突。

## 每次工具调用状态机

```mermaid
stateDiagram-v2
  state "收到完整调用" as Received
  state "权限与参数核验通过" as Validated
  state "副作用执行中" as Running
  state "调用被拒绝" as Denied
  state "实际成功或空结果" as Succeeded
  state "实际执行失败" as Failed
  state "取消并已排空" as Stopped
  state "结果已记录" as Recorded
  [*] --> Received
  Received --> Validated: TC01 核对上下文角色范围与参数
  Received --> Denied: TC02 拒绝未知越权或无效参数
  Validated --> Running: TC03 最终代次检查并认领调用
  Validated --> Denied: TC04 副作用前撤权或配置失效
  Running --> Succeeded: TC05 获取真实成功结果
  Running --> Failed: TC06 获取明确失败结果
  Running --> Stopped: TC07 取消后确认实际退出
  Succeeded --> Recorded: TC08 保存成功回执
  Failed --> Recorded: TC09 保存失败与重试分类
  Denied --> Recorded: TC10 保存拒绝且副作用为零
  Stopped --> Recorded: TC11 保存取消与已发生效果
  Recorded --> [*]
```

调用认领是宿主可定义的执行开始边界，与撤权更新按一致顺序判定；认领前的撤权必须零副作用，认领后的取消记录真实进行中/已提交结果，不声称能撤回已经发送的网络请求。整批 schema 校验、执行前复核和调用去重都保留。旧 modelCallId、Realtime epoch 或另一个工单的回执不能充当本次授权。

`ToolRegistry.authorize(context, call)` 是唯一权限决策入口。声明投影使用同一个决策规则的只读模式，不读取秘密、不运行工具和任意业务闭包。实际执行经过最终检查和调用认领；WorkspaceTools、返回给模型的 ChatTool wrapper、Chief 控制表单及插件桥都不能暴露另一条未绑定入口。服务 adapter 消费已授权调用及限定凭据引用，不再自己维护第二套角色规则。

## 服务、错误和审计

模型推理、网页搜索、ASR、TTS、Realtime 分别有 provider binding。更换 Chief 模型不会自动把它的 key 传给搜索，也不会把语音 key 发送到 OpenAI。已有 apiKey 的兼容与迁移按[服务配置规范](../model/service-capabilities.md)处理；不能先删除字段再靠空值让能力悄悄失效。

DeepSeek 的服务端 deepseek_web_search/deepseek_read_url 由其服务器执行，和本机 function 工具不是同一入口。本轮 Chief/workspace 默认通过应用管理的 SearchService 调独立 API，以保留逐次授权与审计。任何以后启用的 provider-native 能力必须在模型请求前单独授权、标明执行边界并记录提供方事件；不能将其包装成已经经过本机逐查询守卫。

统一结果规则：

- 权限拒绝、失效上下文、无效参数和凭据缺失都有稳定分类；禁止用未知工具或普通网络失败掩盖它们。
- 空搜索结果是成功的空集合，记录 resultCount=0，不同时放一个会被 Staff 解释成失败的 errorCode。
- 网络中断、限流、凭据拒绝和响应无效分别映射为明确失败与重试建议；可重试不等于已经重试，不能自动重复效果未知的写操作。
- 搜索回执至少记录规范化 query、provider/binding 修订、请求/完成时间、结果数量、URL 与实际返回摘要的内容 digest，以及 actor/attempt/config/grant 引用。网页发布时间与本次获取时间分开。
- provider 返回摘要时标为搜索摘要，不伪装成已经读取全文；未返回内容不能生成内容证明。密钥、认证头和凭据原文不得进入声明、回执、日志或模型上下文。

## 模块归属与 ChiefOffice 拆分

| 模块 | 实施职责 |
| --- | --- |
| runtime/api | 宿主无关的 Manifest/身份/绑定/修订/决策与服务端口；复用 ToolSpec。不得反向依赖 settings、permissions 或 Android/Windows |
| runtime/permissions | 规范 actor/profile/resource 策略、授权快照和权威修订读取边界；纯决策输入明确，不能将任意 enabled 闭包当能力判断 |
| runtime/loading | 验证并组合内置、扩展和硬件来源；提供完整规范集合与来源身份，保留插件卸载和生命周期约束 |
| app/assembly | 改造现有 ToolRegistry、同源声明投影、调用守卫、审计及服务装配；不再固定一个 DeepSeekHttp 包办各能力 |
| plugin/tool/search 与 model adapters | WebSearchTool 消费 SearchService/受限凭据 port，不持有 key；提供方 adapter 实现具体 HTTP 协议和错误映射 |
| plugin/standard/settings | 独立服务绑定、凭据引用和配置修订的原子保存、迁移与冲突回执；三个插件页面消费同一宿主 catalog |
| plugin/tool/workspace | ChiefOffice 保留兼容门面；抽出 ChiefPlanner、ChiefExecutor、ChiefToolFactory、ChiefNotifier；已有 Notifications/Reports/Tickets 等能力优先复用 |
| Windows 与 Android 宿主 | 从真实用户/配对/工作区入口创建可信上下文，注入服务和硬件；Realtime 工具桥与普通文字工具使用同一 Registry |

registerBaseTools 拆成研究、工作区、卡片、插件及阶段控制定义/工厂。每个工厂明确输入和输出，不用“9 个参数并返回可空卡片操作”承载无关职责。拆分必须伴随实际调用者迁移；不能只搬文件、复制一份策略或保留旧执行旁路。

## 实施顺序与验收范围

1. **T0 固定事实与测试。** 保存当前源码身份、可达调用链和正反例。角色缺口与重复名现有保护分别记录，不把审计推断冒充已复现的远端越权。
2. **T1 角色边界。** 建立 Manifest 与上下文，先贯通 WorkspaceTools/Chief 节点/实际执行入口。缺 actor 不允许默认 STAFF；保留工作区、卡片、原件和 shell 检查。
3. **T2 独立服务。** Search/ASR/TTS/Model/Realtime binding 与凭据作用域、配置失效和迁移一起实现；GitHub 有独立能力开关。
4. **T3 合并全部工具来源。** ChiefResponseTools、插件/native bridge、Assistant 与 Realtime 都采用同源投影和执行检查；原全局重名/schema 验证保留。
5. **T4 三页界面。** 按官方/额外/硬件拆页，紧凑列表、独立状态和按需配置，完成桌面/手机及键盘交互验收。
6. **T5 Realtime 接口衔接。** 既有 Windows 首版协议、取消、实际播放位置和独立凭据要求不减；工具调用补当前上下文、失效及回执关联测试。未实现的实时语音能力不得标成可用。
7. **T6 拆分与闭环。** 用已冻结行为回归约束 ChiefOffice 拆分，移除旧真值和旁路，验证定义、声明、执行、审计和界面一致。

测试必须覆盖 actor 允许/拒绝、Staff 管理拒绝、声明后撤权、旧/新尝试、配置 ABA、库切换、provider/key 不混合、无凭据和无能力、完整组合重名、schema 零副作用、真实空结果、失败重试分类、审计脱敏、Realtime 旧 epoch 及插件三页。使用真实生产入口配隔离服务/存储；断言 provider 调用、文件变化、提交次数和持久回执，不能只比较状态名。

测试按[目录约定](../../dev/checks/test-layout.md)放在所属模块。基础入口包括 `:app:assembly:test`、所属 settings/adapter/harness 测试与真实 Windows 契约；浏览器用实际装配资源和受控宿主 fixture。新测试尚无实现时保留真实失败，编译或环境阻塞单独报告，不能用 mock 授权器、跳过断言或改测试阈值造绿。

交接包包含源码基线、详细模块清单、固定测试与命令、首轮失败原因、迁移/旧格式兼容、逐阶段完成回执及未验证设备/provider 场景。并发开发使用明确文件所有权；发布只消费独立封存候选，不把本轮尚未完成的权限重构混入已在执行的发布。

