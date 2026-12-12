# 模型与服务能力配置

把 Chief 的模型切换到另一家服务商后，网页搜索仍应使用用户选择的搜索服务，录音识别和朗读也各自保留原来的绑定。开启 GPT Realtime 则需要单独选择模式和 OpenAI 凭据；保存一个模型 key 不应同时启用搜索、语音或工作区工具。

配置按五种用途分别管理：模型推理、网页搜索、ASR、TTS、Realtime。每项明确显示提供方、端点、凭据引用和可用状态；同一服务商支持多项能力，不意味着这些绑定自动继承。即使用户选择相同的实际密钥，各能力的授权和修订也分别管理。

**实施状态。** 本仓已有固定 DeepSeek 搜索及旧 ASR/TTS 调用；独立服务绑定、统一上下文失效和本页迁移流程是本轮实现要求。官方提供某项 API，不等于本仓已经接入或通过真实服务验收。工具授权的主契约见[统一工具访问](../harness/tool-access.md)。

## 官方能力与本仓接线

以下事实按 2026-11-30 的官方页面核对；“本仓已用”指源码中的实际调用路径。

| 能力 | 官方提供 | 本仓已用 | 待接入或调整 |
| --- | --- | --- | --- |
| 模型推理与 function calls | DeepSeek 提供 Chat Completions 及客户端工具调用协议。[官方工具调用](https://api-docs.deepseek.com/guides/tool_calls/) | `CompletionsModelSession` 调用 `/chat/completions`；角色模型已有独立配置。 | 工具声明和执行统一到 Manifest、Registry 与授权上下文。 |
| 独立网页搜索 | `POST /v1/tools/search` 返回结构化结果；query 为 1–128 个 Unicode 字符，count 为 1–50，默认 10。[Search](https://api-docs.deepseek.com/api/search/) | `DeepSeekSearchApi` 已调用该路径，当前网关默认 count=5、`need_content=false`，仍取旧 `apiKey`。 | 改为显式搜索绑定，统一参数校验、取消和搜索回执。 |
| 网页读取 | `POST /v1/tools/fetch` 返回标题及 Markdown 正文。[Fetch](https://api-docs.deepseek.com/api/fetch/) | 未见这个 DeepSeek 端点的生产适配；现有网页工具不等于此服务已接线。 | 有需求时另行声明能力、资源限制和授权。 |
| OCR | `POST /v1/tools/ocr` 接收文档或图片，按页返回识别结果。[OCR](https://api-docs.deepseek.com/api/ocr/) | 未见这个 DeepSeek 端点的生产适配。 | 不自动替换现有文件读取；须核对页序、截断状态和原件身份。 |
| ASR | `POST /v1/tools/asr` 一次上传完整音频文件，支持 16-bit PCM WAV 或 Ogg Opus，返回完整转写。[ASR](https://api-docs.deepseek.com/api/asr/) | `DeepSeekAudioApi` 上传 WAV；长输入按现有规则分成多个文件请求。 | 独立 ASR 绑定；不得把整文件转写称为双向实时语音。 |
| TTS HTTP | `POST /v1/tools/tts` 边合成边流式返回音频；支持 WAV 或 24 kHz、单声道、有符号 16-bit PCM。[TTS](https://api-docs.deepseek.com/api/tts/) | `DeepSeekAudioApi` 请求 PCM；`DeepSeekHttp.postBytes` 先收完整个响应再返回 `ByteArray`。 | 独立 TTS 绑定；若消费 HTTP 音频流，另验收首帧、取消与背压。 |
| TTS WebSocket | 同路径 `wss://api.deepseek.com/v1/tools/tts` 支持分段提交文本。[TTS](https://api-docs.deepseek.com/api/tts/) | 未见该 WebSocket 通道的生产适配。 | 这是流式文本转语音，不是 GPT Realtime，也不承担语音输入理解。 |
| 服务端 Web Tools | `deepseek_web_search`、`deepseek_read_url` 由服务端执行，客户端不执行这些调用。[Web Tools](https://api-docs.deepseek.com/guides/web_tools/) | 当前应用管理搜索使用独立 Search API。 | Chief/workspace 默认不声明这些服务端工具，不能借此绕过逐次授权。 |
| GPT Realtime | OpenAI 的语音会话支持音频交互与工具请求。[模型](https://developers.openai.com/api/docs/models/gpt-realtime-2.1) | 已有[接入需求和契约测试](../standard/voice/gpt-realtime.md)，不能据此宣称 Windows 端到端接通。 | Windows 首版、独立 OpenAI key、显式开启，工具仍经统一授权。 |

无需为了覆盖官方目录而接入全部 API。选择列表只展示本机已安装、实现了对应能力的 adapter；“支持模型推理”不能推导为“支持 Search、ASR、TTS 或 Realtime”。

服务端 Web Tools 与客户端 function calls 的执行者不同。前者由模型在服务端决定检索或读取；后者向客户端提出工具请求，由宿主校验和执行。不能把服务端检索结果包装成一条从未发生的本地工具授权回执。

## 独立绑定与凭据引用

每项服务绑定以 `provider + endpoint + credentialRef + revision` 为原子单元。先验证完整草稿，再用原修订比较提交，最后读回实际保存值；不分别拼接另一个窗口的 provider、URL 和 key。

| 字段 | 含义与边界 |
| --- | --- |
| `capability` | 本次用途，例如 `model`、`search`、`asr`、`tts`、`realtime`；不能由模型参数自行升级。 |
| `provider` | 已注册的能力实现及协议标识；服务商名称本身不是能力证明。 |
| `endpoint` | 经过该 adapter 校验的规范地址；不能从当前角色模型地址猜出搜索或语音端点。 |
| `credentialRef` | 本机受信凭据存储的引用；不是 key 明文，不进入模型工具参数。 |
| `revision` | 配置与凭据绑定的运行代次；轮换、停用、重新启用后不得复用旧许可。 |
| `scope` | 库身份、宿主范围和 provider 安装 epoch；跨库或换提供方后重新绑定。 |

凭据仅在授权通过、准备发送请求时解析。未配置、角色不支持、工作区拒绝或上下文已失效时，网络请求数必须为零；不通过读取另一个角色的 key 兜底。

是否需要凭据由已安装 adapter 的明确能力描述决定。无需认证的搜索服务或本机系统朗读不应被通用“key 非空”条件阻止；仅当该 provider 要求凭据而引用缺失时返回 missing_credential。无需认证也不能绕过角色、用途、资源和当前代次检查。

按键录音、朗读预览等用户入口使用宿主签发的明确用途与资源所有权上下文，不伪造 Chief/Staff 身份。模型触发的服务调用必须携带对应 ToolAccessContext 的许可；没有工作区或角色信息不能解释为全权限。

模型角色继续使用自己的配置和修订；搜索服务不作为第四个模型角色塞进 `roleModels`。新搜索凭据默认保留本机加密范围，不加入普通可同步偏好。跨设备同步若需要扩展，须另行定义加密传输与冲突规则。

公开服务配置的 `serviceId` 使用 `search`、`asr`、`tts`、`realtime`；`web_search` 是工具 ID，`webSearchEnabled` 是旧设置字段，不能混为同一标识。模型仍按 Assistant、Chief、Staff 分别绑定，不合并成一个共享模型密钥。厂商 adapter 保留其规范端点，选择哪个 adapter 由绑定决定，不能把任意模型 base URL 拼上 DeepSeek 工具路径。

旧 `AppSettings.apiKey` 仍被现有 ASR/TTS 使用。迁移时保留语音兼容，不静默复制成搜索、角色模型或 Realtime key。搜索绑定不明确时显示待确认；用户明确选择 provider、端点和凭据引用后才启用新路径。

已经明确保存的角色模型配置原样保留。环境变量凭据若继续支持，必须有服务及端点范围内的显式引用；不写回设置，也不为所有 provider 自动补 key。

GitHub 公共仓库工具继续使用自己的插件开关、角色和工作区授权，**不复用 `webSearchEnabled`**。迁移先保留旧设置的实际允许/拒绝结果，避免拆开开关时意外扩大权限；之后停用搜索不再连带停用 GitHub。

同一值被改成另一值后再改回来，也产生新运行代次。内容摘要用于核对字节，不能单独充当撤权 epoch；旧调用不得因 key 再次相等而复活。

## 请求绑定与工具执行

默认 Chief/workspace 的 `web_search` 由应用调用 Search API，经过统一 Registry。`ToolManifest` 描述能力，`ToolAccessContext` 固定角色、工作区许可、实际消费的配置快照和 attempt；具体结构以[统一工具访问](../harness/tool-access.md)为准。

每次调用按以下顺序进行：

1. 核对 context、库身份、attempt、provider epoch 和凭据修订仍有效。
2. 核对角色、初始许可与当前许可的交集，并校验同一份参数 schema。
3. 解析已绑定的凭据引用，向指定 adapter 发出带取消身份的请求。
4. 返回前再次核对 context；失效结果不得交付，已产生的调用事实仍记入审计。

`ToolSpec` 与既有完整 JSON Schema 是 wire 声明来源；provider 的工具目录、UI 展示和角色默认表使用 Manifest 的派生视图，不再手写另一套可执行名单。

如果 provider 的原生工具在服务端自动执行，宿主不能假装在每次内部检索前调用了 `authorize`。因此该功能不能替代本轮默认 Search API 路径；未来若启用，须单独评估授权粒度、出网范围及审计语义。

不同 provider 的原生 schema 支持范围可能不同。宿主保留完整约束，按[模型与 Harness 边界](model-harness-boundary.md)协商原生或宿主校验；不支持时明确拒绝，不静默删除约束。

Search 查询只规范化一次，并记录实际发送的 query。超长输入在发送前按契约拒绝；不把当前 `query.take(128)` 的静默截断当成完整查询已执行。

## 服务配置状态机

图描述一项绑定及其调用租约。并行调用分别记录轨迹和 attempt；草稿不是运行许可。重新读到有效配置只产生新 context，不自动恢复旧请求、打开麦克风或重放工具。

```mermaid
%%{init: {"layout":"elk","state":{"nodeSpacing":100,"rankSpacing":100,"useMaxWidth":false}}}%%
stateDiagram-v2
    direction LR
    state "未配置或已失效" as Unavailable
    state "待校验配置草稿" as Draft
    state "当前绑定可用" as Ready
    state "持有调用租约" as Calling
    state "正在取消并等待退出" as Draining
    [*] --> Unavailable
    Unavailable --> Draft: SC01 显式编辑服务绑定
    Ready --> Draft: SC02 编辑当前配置
    Draft --> Draft: SC03 校验或修订冲突保留草稿
    Draft --> Ready: SC04 原子保存并读回新修订
    Ready --> Calling: SC05 当前上下文授权后发起调用
    Calling --> Ready: SC06 同修订返回并交付结果
    Ready --> Unavailable: SC07 撤权轮换或库切换
    Calling --> Draining: SC08 在途失效或取消
    Draining --> Unavailable: SC09 确认资源退出
    Unavailable --> Ready: SC10 读取有效配置建立新上下文
    Calling --> Ready: SC11 调用失败并保留失败回执
    Unavailable --> Unavailable: SC12 拒绝未配置或旧上下文调用
```

SC02 的草稿不替换持久化配置；已发起请求仍使用其冻结快照。保存新版本时，旧租约按 SC08 失效，不能让旧请求读取一半新配置。图中的 SC11 仅适用于 context 仍有效的失败；已撤权请求必须走 SC08–SC09。

| 边 | 必须观察的事实 |
| --- | --- |
| SC01 | 用户选择明确 capability/provider；不从角色模型自动复制凭据。 |
| SC02 | 草稿引用原修订，原值和密文仍保留；编辑动作未发请求。 |
| SC03 | 非法端点、未知能力、缺凭据或 CAS 冲突拒绝；当前记录不变。 |
| SC04 | 一次事务保存完整绑定，读回新 revision；不能混出“旧 provider＋新 key”。 |
| SC05 | 授权身份与 adapter、请求参数对应；拒绝时网络及工具副作用为零。 |
| SC06 | 结果关联原调用、provider、修订；返回前许可仍有效。 |
| SC07 | 停用、凭据轮换、provider 更换或库切换使旧 context 失效。 |
| SC08 | 停止发新请求，取消本调用的网络/会话资源，迟到结果不交付。 |
| SC09 | 实际退出得到确认才释放 owner；超时保留未退出事实，不报告已关闭。 |
| SC10 | 重新读取已明确保存且仍允许的绑定；新 epoch 不复用旧调用身份。 |
| SC11 | 记录失败类型、重试决定和实际请求次数；不得伪造成功结果。 |
| SC12 | 未配置、未知 provider、旧 revision/epoch 均拒绝；不回退到其他 key。 |

## 空结果 失败与审计

搜索响应明确包含 `results: []` 时，是“成功检索但没有结果”：保存 query/provider/time/digest，返回空集合，不计为网络失败，不触发重复失败升级。缺少 `results`、结构损坏或不支持的响应格式则是协议失败。

配置错误、授权拒绝、凭据无效、限流、网络错误、取消和协议错误分别记录。只有明确可重试的暂时错误才进入有界重试；重试前重新核对 context，尊重取消及 provider 的重试信息。

搜索失败不偷偷切换 provider、模型或凭据。上游错误原文可能包含敏感值；对用户返回稳定错误码与安全说明，对诊断使用已注册的实际服务秘密脱敏。

每条调用至少保留：

- 逻辑调用 ID、执行 ID、request ID、attempt、role、workspace 与库身份。
- Manifest/schema 版本、provider/protocol、配置 revision、provider epoch；不记录 key 或可复用授权。
- 原始及实际 query、开始/完成时间、重试次数、HTTP/协议结果、结果数量与内容摘要。
- 授权拒绝、返回前复核、取消、资源退出与是否实际交付的事实。
- 搜索引用的 URL、标题和提供方摘要；摘要不能冒充已读取的原网页。

`ToolExecution`、`ToolReceipt` 和现有诊断链继续承载结果。结构化搜索观察可由不可变引用加摘要关联；不能只凭模型说“已搜索”补写搜索回执。

## GPT Realtime 的独立边界

沿用[GPT Realtime 接入需求](../standard/voice/gpt-realtime.md)：Windows 是首版，用户显式开启，旧语音模式保持默认。使用独立 OpenAI 凭据引用，不借用 DeepSeek 语音 key、GptDot/CLI 登录或配对宿主凭据。

现有方案采用 `gpt-realtime-2.1` 和手动轮次；协议、PCM、实际播放截断及历史提交细节由该文档维护，避免在这里复制第二份协议表。[OpenAI 模型说明](https://developers.openai.com/api/docs/models/gpt-realtime-2.1) · [WebSocket 接入](https://developers.openai.com/api/docs/guides/voice-websockets?api=realtime)

Realtime 的完整 tool-call response 仍经同一 Manifest、Registry、`ToolAccessContext` 和 epoch 检查；provider 不持有工具执行器。旧会话事件、重复 call ID、撤权后的结果不能触发工具或写历史。

Realtime key 或模式变化须使旧 session context 失效，取消并确认连接、采集和播放退出后再建立新 epoch。普通结束录音不等于关闭会话；取消录音不 commit，打断行为沿用既有 RT 状态机。

DeepSeek TTS WebSocket 只解决分段文本合成音频，不能替代 Realtime 音频输入、对话状态、工具请求和会话生命周期。

## 迁移原件与回退

1. 识别已知旧设置格式，保留完整旧密文及其版本、来源和摘要。坏记录、解密失败、未知字段或库身份不符时拒绝，不覆盖为默认设置。
2. 保留已保存的 `roleModels` 和旧语音 `apiKey`。新搜索及 Realtime 绑定缺失时标为未配置/待确认，不从模型或语音 key 自动填充。
3. 将旧搜索/GitHub 的实际允许结果转换为各自开关的初始约束；只迁移已有授权，不因新目录项出现而默认放开。
4. 使用原修订进行配置提交；旧表单对未知新字段视为未编辑或明确拒绝，不能清空新绑定、恢复撤权或把两个 provider 的字段混合。
5. 新路径启用前验证加密保存、旧模式兼容和失败回退。记录迁移结果，重启/重复读取不再次迁移，显式清空不会触发旧值复活。
6. 回退采用有版本的读取器和新的配置代次，先取消在途调用，再恢复已核验原件。不能回放旧授权 epoch、覆盖迁移后用户的新编辑或用旧回执冒充新执行。

如旧版本不能理解新配置，保留原件并阻止破坏性降级；不要删除新字段让旧版“勉强可读”。新旧模型、搜索和语音设置在回退测试中分别比较。

## 测试矩阵

| 场景 | 可复用入口 | 必须证明 |
| --- | --- | --- |
| 不同服务商混合配置 | `AppSettingsTest`、`LibrarySettingsTest` | 模型、搜索、ASR/TTS、Realtime 不串 key；只请求选择的 adapter/endpoint。 |
| 并发保存与轮换 | `LibrarySettingsTest`、`SharedModelSettingsContract` | 原子绑定、冲突保留草稿；A→B→A、库切换、撤权后重启均拒绝旧 context。 |
| 角色和工作区限制 | `WorkspacePermissionsContract`、`ToolPluginsContract` | Chief/Staff 的同名工具走同一授权；禁用、换 provider 和返回前撤权都无越权交付。 |
| 搜索协议 | `DeepSeekSearchProtocolTest` 与受控 HTTP fixture | query 的 Unicode 长度、count、URL/auth 归属、空数组成功、缺字段失败和取消。 |
| 审计与重试 | `StaffDeliveryContract`、`DiagnosticLogTest` | query/provider/time/digest 可复核；失败分类一致；不同服务 key 的 canary 不泄漏。 |
| 复合工具声明 | `ToolRegistryTest`、`ToolDeclarationTest`、`ModelLoopTest` | 重名拒绝、完整 schema 保真、未授权/残缺批次零副作用。 |
| ASR/TTS 兼容 | 语音模块既有测试与假服务 | WAV 请求、实际 PCM 格式、旧 key 兼容；不把缓冲整段音频标成流式首帧。 |
| Realtime | `GptRealtimeSessionContractTest`、跨模块旅程 | 独立 key、当前 epoch、完整 response 后授权；旧 Assistant/TTS 不能重复处理回答。 |
| 迁移和回退 | 设置迁移夹具及加密库副本 | 原件保留、旧表单不覆盖、新字段明确处理、显式清空不回填。 |
| 可选官方能力 | 独立 Fetch/OCR/TTS WS adapter fixture | 未安装不声明；接入后再验证资源边界、协议及同源回执。 |

新测试读取“服务配置状态机”，固定 SC01–SC12 中文标题，并从真实设置事务、请求捕获和退出回执形成轨迹。解析 Mermaid 或构造一条合法最短路径，不能代替实现通过。

单元/协议测试使用隔离设置、固定 canary、假服务和受控取消点。真实 provider 验收另行绑定明确测试凭据与请求范围；此文档不要求操作用户正式资料、公开发布或自动常听。

## 模块归属

| 责任 | 归属 |
| --- | --- |
| 能力、上下文与回执类型 | [runtime/api](../../../../runtime/api/build.gradle.kts) 的纯类型；平台、协议 JSON 和秘密存储不进入通用接口。 |
| 配置编辑与加密迁移 | [settings](../../../../plugin/standard/settings/src/LibrarySettings.kt)、`SettingsEdit`；沿用事务、原修订和读回回执。 |
| 服务协议适配 | [model adapters](../../../../plugin/model/support/build.gradle.kts)、[voice](../../../../plugin/standard/voice/build.gradle.kts)；按实际能力装配，不以服务商名字推断通用端口。 |
| 搜索工具与授权 | [WebSearchTool](../../../../plugin/tool/search/src/WebSearchTool.kt)、统一 Registry 与 Harness；provider 只接收已授权请求。 |
| 宿主装配与资源所有权 | [app/assembly](../../../../app/assembly/build.gradle.kts)、Android/Windows 宿主；解析凭据引用、绑定 context、取消并确认退出。 |
| 验收 | 纯类型/模块测试就近；跨授权、配置、语音和历史旅程归 `dev/checks/integration/application`。 |

上述类型是本轮实现目标，不能仅凭文件名或 UI 显示“已配置”就宣称端点可用。模块移动时同步测试归属、冻结源码输入、生成目录和文档链接。

## 官方依据与核对范围

DeepSeek Search、ASR、TTS、Web Tools、Tool Calls、Fetch、OCR 页面在 2026-11-30 本轮采集中均返回 HTTP 200，正文和摘要保存在 `official/fetch-services.json` 及同名文本缓存；能力表链接指向对应官方页面。

OpenAI 模型与 WebSocket 页面在本轮重新访问时返回 HTTP 403，记录于 `official/fetch-initial.json`。Realtime 内容沿用同日早前已归档的官方模型、WebSocket 和事件文档，以及既有 GPT Realtime 方案；这不代表本轮抓取成功，也不代表真实会话已验收。

配置保存、工具授权及 provider 的实际调用结果分别留证。官方提供、本仓已有调用和待实现接线必须持续分列维护。
