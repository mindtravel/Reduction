# 搜索能力的分层与验收设计

用户给 Chief 配好模型，却发现它说不能联网；或者语音密钥一清空，Staff 的搜索就消失。系统应当明确告诉用户“搜索服务未配置”“当前工作区禁用搜索”或“搜索服务认证失败”，并让同一份判断同时决定模型拿到的工具和实际调用能否执行。

本设计把搜索作为独立能力接入现有模型与工具架构。聊天模型、搜索服务、语音服务各自绑定提供方与凭据。Chief 可以在获准的规划、监督、汇报和执行阶段使用搜索；是否能用由宿主根据本次角色、阶段、工作区及当前配置统一计算。本页是待实现的设计与验收要求，现有回归实测结果另行记录。

## 当前缺陷与修复边界

当前 `ChiefOffice.registerBaseTools` 构造 `WebSearchTool(searchGateway, cfg.apiKey)`，启用条件也读取顶层 `apiKey`。这个字段归语音配置。角色模型的 `chiefApi`、`staffApi` 有独立密钥，但搜索没有独立配置绑定。`ModelGraph` 又把搜索固定为 `DeepSeekSearchApi`。

角色声明和执行入口也没有统一覆盖：`WorkflowRole.CHIEF` 与默认 `tools.json` 没有 `web_search`；Chief 的阶段循环主要接入查卡、材料和管理工具；节点工具目录按 Staff 的基础工具策略创建。`actor=CHIEF` 的执行节点仍可能从这个目录获得搜索，实际检查的却是 Staff 权限。因此，不能说所有 Chief 回合都完全没有搜索，也不能只把字段替换成 `cfg.staffApi.key`。解析上下文必须包含真实 actor、phase、workspace 和执行代次。

参见 [WorkflowPolicy](../../../runtime/permissions/src/WorkflowPolicy.kt)、[默认工具策略](../../../plugin/skill/resources/workflow/tools.json)、[ChiefOffice](../../../plugin/harness/agent-company/jvm/src/chief/ChiefOffice.kt)、[ChiefResponseTools](../../../plugin/harness/agent-company/jvm/src/chief/ChiefResponseTools.kt)、[ModelGraph](../../../runtime/assembly/src/model/ModelGraph.kt)、[WebSearchTool](../../../plugin/tool/search/src/WebSearchTool.kt)。

**搜索提供方不必等于聊天模型提供方。** 使用 ChatGPT 规划、使用独立搜索服务检索，是有效组合。只有适配器实际支持且用户明确绑定的搜索服务才能执行。聊天兼容接口或模型自带联网功能，不自动等于本应用的 `web_search` 接口；不能凭模型名称推断支持，更不能把其密钥传给另一个提供方。

## 总体分层

```mermaid
flowchart TD
    Config[搜索设置 与本机凭据引用] --> Resolve[统一能力解析与装配]
    Policy[角色 阶段 工作区策略] --> Resolve
    Providers[已安装工具与搜索适配器目录] --> Resolve
    Resolve ==> Effective[本次有效能力与不可用原因]
    Effective ==> Registry[Chief 与 Staff 的阶段工具目录]
    Effective --> UI[电脑 手机 状态显示]
    Registry ==> Tool[WebSearchTool 语义参数与结果]
    Tool ==> Gateway[已绑定的搜索服务端口]
    Gateway ==> Provider[搜索提供方适配器]
    Provider --> HTTP[对应地址与对应凭据的实际请求]
    classDef main fill:#243d35,color:#fff,stroke:#243d35
    class Effective,Gateway main
```

在现有 `ToolRegistry`、`WorkspaceTools`、`CapabilityPackages` 和配置解析层上增加必要的装配约定，不另建一套插件运行时。先以搜索贯通，再按同一约定检查其他带凭据或跨角色的工具。

| 所在模块 | 唯一职责 | 不应承担的职责 |
| --- | --- | --- |
| `runtime/api` | 能力 ID、角色上下文、可用性结果和搜索请求／结果端口；只包含通用契约 | HTTP、具体厂商、完整 AppSettings、界面规则 |
| `runtime/permissions` | 编译时角色上限、阶段与工作区授权的判定 | 猜测服务凭据、创建 HTTP 客户端 |
| `plugin/standard/settings` | 搜索绑定的编辑、校验、版本、保存及读回；借用现有受保护的设置存储 | 把原始密钥交给模型或由页面重写可用性逻辑 |
| `runtime/assembly` | 合并配置、插件与权限事实，得到有效能力，连接已绑定端口和工具实例 | 为每个角色复制一套搜索注册条件；隐藏地选择其他账户 |
| `plugin/tool/search` | 搜索参数、结果规范化及工具协议 | 读取顶层语音 key、选择 Chief／Staff 的聊天模型、修改工单流程 |
| `plugin/model/adapters` 的搜索适配器 | 搜索提供方协议、认证及 HTTP 调用；实现通用搜索端口 | 读取 AppSettings、判断业务角色权限、从聊天模型选择猜测搜索提供方 |
| `plugin/harness/agent-company` | 为真实角色及阶段请求工具目录，执行工具循环并传递实际回执 | 硬编码搜索提供方、手工取 key、绕过阶段策略 |
| 平台与 UI | 配对鉴权、传输、展示宿主解析结果及设置保存回执 | 根据“key 非空”自行判定可搜索；向手机分发主机密钥 |

第一版沿用现有适配器模块，把搜索协议实现归到 `plugin/model/adapters/src/search/`，通过独立工厂接口交给装配层。聊天、搜索和语音分别构造绑定，不能再由一个默认 `ModelGraph` 暗中决定三者的提供方。现有 `SearchGateway` 的通用值类型可保留兼容迁移；不为文件归类新增 Gradle 模块、反向依赖或重复源码根。`loading` 和 `permissions` 不得反向引用 settings 中的解析器或 assembly 中的 ToolRegistry；它们只处理通用类型与自身事实。

## 显式配置与绑定

搜索配置使用版本化的 `SearchBinding`，至少包含 `enabled`、`providerId`、`endpointRef`、`credentialRef` 和配置修订号。`credentialRef` 指向本机受保护的凭据记录；该记录注明提供方、用途和允许的服务端点。秘密值只在发送请求的适配器侧解析，不进入工具参数、模型上下文、能力快照和普通诊断。

同一服务账户可以被模型、语音和搜索共同使用，但必须分别建立明确绑定。用户可选择复用一份兼容账户，宿主核对提供方、端点及用途后保存引用；不能在每次调用时按“当前角色模型的 key”动态猜测。凭据类型由配置记录及提供方协议确定，不能靠 key 的字符串前缀识别。

一份搜索绑定可以供多个获准角色使用，也可以通过策略选择不同绑定；选择规则必须明确且可解释。第一版优先支持一个默认搜索绑定及明确的角色覆盖，未配置覆盖时引用同一默认绑定。角色覆盖指向固定搜索绑定，不引用随模型切换而变化的隐式 key。

`WebSearchTool` 的调用面只接受搜索请求和调用上下文。它不再提供 `apiKey: String` 构造参数；搜索端口也不再让调用方随请求传入裸 key。装配工厂一次性绑定提供方、端点、凭据引用与修订号，产出可调用的搜索端口。适配器内部仍需设置认证头，但没有机会从 ChiefOffice 接收“碰巧非空”的语音 key。

```kotlin
interface SearchService {
    fun search(request: SearchRequest, context: CapabilityCallContext): SearchOutcome
}
// SearchRequest 只包含 query、count 等业务参数。
// actor、phase、scope、epoch、取消信号及绑定版本由宿主传入 context。
// SearchOutcome 区分 Results、Empty、Failure，并保留实际 callId 和来源。
```

模型的工具参数不能指定 provider、endpoint、credentialRef 或授权角色。无凭据的公开搜索服务可以在提供方描述中声明无需认证，并经过相同绑定校验；不能把“所有搜索都必须 key 非空”写成新的通用条件。

有效绑定版本包含配置、被引用凭据记录、端点记录、提供方实例和授权／工作区绑定的代次，不能只看 `SearchBinding.revision`。保持引用 ID 不变而原位轮换密钥或修改端点，也必须使旧句柄失效。这个版本只包含搜索实际依赖的事实；无关的语音或聊天模型设置变化不能让搜索失效。调用前取得绑定租约的步骤是本地“准许发送”的判定点，后续撤权和取消按已发送请求处理。

更换聊天模型时，既有显式搜索绑定保持不变。更换搜索地址时，需要重新核对凭据与目标端点的绑定；不能向新地址自动发送旧账户的凭据。跨站重定向不得携带认证头。找不到适配器或没有提供方支持证据时，返回 `provider_unsupported`，不静默落到 DeepSeek。

## 同一份有效能力决定声明与执行

统一解析器返回 `EffectiveCapabilities`：安全的上下文与版本、可调用目录，以及当前角色有权获知的不可用原因。模型声明和实际 `ToolRegistry` 从同一结果构造，保证声明中每一个工具都有对应执行实现。每个注册工具携带能力描述、依赖、工厂和协议版本；单有工具名称而没有工厂时，构建或启动校验失败。

角色安全上限和用户启用策略是两个不同层次，继续保留。角色上限集中维护；发行 `tools.json` 默认值及角色文档由相同描述生成或强校验，不能靠三处手填保持一致。用户策略只能收窄编译上限，插件不能自行扩大 Chief、Staff 或管理权限。

Chief 的规划、监督、汇报、执行节点和直接咨询必须逐项有明确的阶段策略。第一版允许获授权的 Chief 在这些阶段搜索；Staff 的执行阶段也允许。Assistant 保留原委派职责，不因本次修复自动增加联网能力。新增工具应进入统一阶段目录，不再给 `ChiefResponseTools.request` 为每项能力增加一个特殊参数。现有查卡和任务管理的作用域检查、生命周期和回执要求必须保留。

阶段工具目录包含必要的提交表单和获准的业务工具。搜索与 `submit_plan`／`submit_report`／`supervise_node` 同轮出现时，先返回实际搜索回执，再提交依赖这些结果的表单；不得把尚未执行的搜索当作已知事实。资料分页、格式纠正、重试和恢复都沿用真实调用 ID 及结果关联，不能让搜索工具或结果在另一条入口中消失。模型的工具协议兼容仍由现有模型／Harness 协议处理；不能为加入搜索擅自切换模型、关闭思考或发送该模型不支持的强制工具参数。

已保存的工具引用在执行前仍要复核当前工作区、角色、阶段、插件版本和搜索绑定。配置在声明后变化时，旧调用返回 `binding_changed`；权限撤销返回 `permission_denied`；不会改用新的密钥或另一个服务继续旧请求。重新解析后才能进行下一次有效调用。

直接咨询还有两条必须显式接入的路径：[ChatController](../../../plugin/standard/chat/src/conversation/ChatController.kt) 当前在 `recipient != null` 时清空通用 capabilities；[PhoneAssistantEndpoint](../../../platform/windows/src/pairing/PhoneAssistantEndpoint.kt) 又把配对 Chief 的模型工具限制为 `CardReadTools.names`。两处都要绑定宿主确认的 `role=chief、phase=consult、workspace、设备授权代次`，从同一能力结果生成目录、核对模型代理请求并授权远程执行。不能只放宽名称白名单，也不能借 Assistant 的扩展 scope 绕过 Chief 咨询的目标绑定。

## 可解释的不可用状态

| 结果 | 给用户和模型的含义 |
| --- | --- |
| `ready` | 本地配置和授权允许发起搜索；不声称外部账户已验证或网络一定可达 |
| `disabled_by_setting` | 搜索开关关闭 |
| `role_not_supported` / `phase_not_supported` | 当前角色或阶段未获该能力 |
| `denied_by_workspace` | 当前工作区明确禁止搜索 |
| `provider_unsupported` / `provider_not_installed` | 已选搜索服务没有可用适配器 |
| `missing_binding` / `missing_credential` | 尚未绑定搜索服务或其所需凭据 |
| `credential_incompatible` / `endpoint_unbound` | 凭据用途或服务地址与绑定不符 |
| `binding_changed` / `permission_denied` | 已声明后，调用前配置或授权发生变化 |

解析器不通过隐藏的付费探测证明 `ready`。一次真实调用另有 `auth_failed`、`rate_limited`、`network_failed`、`timeout`、`cancelled`、`invalid_response` 等结果。零结果是成功的空结果，不等于网络失败或工具不可用。最近一次服务错误应在状态页可见，但不能永久改写用户的角色权限。

不可用工具可以不出现在可调用函数列表中，但必须通过同一快照说明原因，避免模型只看到“没有这个工具”便推断自己没有网络。只展示当前主体有权获知的信息，不泄露其他角色账户、凭据或私有服务地址。电脑及手机读同一宿主快照；离线或快照过期时显示待核验，不由前端根据旧缓存宣称就绪。

## 调用状态机

一次模型轮次先解析能力。真正发送 HTTP 前取得绑定到本次配置版本的调用凭据，并完成当前授权校验。提交点以前撤权的请求不发出；请求已经发送后发生撤权或取消，则尽力终止，记录实际进度和旧绑定版本，不能宣称已经收回远端请求，也不能把结果标成来自新绑定。

```mermaid
stateDiagram-v2
    state "上下文待解析" as Pending
    state "允许发起调用" as Ready
    state "当前不可用" as Unavailable
    state "搜索进行中" as Running
    state "有实际结果" as Results
    state "成功但无结果" as Empty
    state "调用失败" as Failed
    state "调用前被拒绝" as Rejected
    state "已请求取消" as Cancelled
    [*] --> Pending
    Pending --> Ready: SC01 解析配置角色阶段和绑定成功
    Pending --> Unavailable: SC02 返回结构化不可用原因
    Ready --> Running: SC03 复核授权并发出绑定请求
    Running --> Results: SC04 收到并校验实际搜索结果
    Running --> Empty: SC05 服务成功返回空结果
    Running --> Failed: SC06 认证限流网络或协议失败
    Ready --> Rejected: SC07 发现绑定或插件版本已变化
    Ready --> Rejected: SC08 发现角色工作区或设备授权撤销
    Ready --> Ready: SC09 同一修订重复解析结果一致
    Running --> Cancelled: SC10 传播取消并记录实际请求状态
    Unavailable --> Pending: SC11 新配置触发重新解析
    Results --> [*]
    Empty --> [*]
    Failed --> [*]
    Rejected --> [*]
    Cancelled --> [*]
```

| 边 | 独立可观察证据 |
| --- | --- |
| SC01、SC02、SC09 | 宿主安全快照、真实模型请求的工具声明、对应目录和 UI 展示一致；不能只检查源码中有名称。 |
| SC03 | 隔离 HTTP 服务实际收到的地址、方法、认证哨兵、参数与配置版本一致，次数准确。 |
| SC04、SC05 | 下一轮模型请求包含原调用 ID 对应的实际内容／空结果及来源；不能用工具返回字符串模拟模型已收到。 |
| SC06 | 具体错误码和关联调用 ID，诊断无密钥；不能写成成功或零结果。 |
| SC07、SC08 | 旧工具句柄真实调用被拒绝，测试 HTTP 服务收到 0 次请求。 |
| SC10 | 取消传到真实请求对象，记录是否已发出、是否已终止及结果处理；无后续重试偷偷发送。 |
| SC11 | 设置真实保存并读回，重新解析使用新版本；错误配置原值及诊断可保留核对。 |

## 目录与依赖约束

编辑路径沿现有模块组织，测试与源码对称，不新增一个万能服务模块。建议的新增文件如下；实现时优先扩展已有同职责接口，避免同名的第二套注册系统。

```text
runtime/api/src/capability/Capability.kt
runtime/api/src/search/Search.kt
runtime/permissions/src/CapabilityAccess.kt
runtime/assembly/src/tools/CapabilityResolver.kt
runtime/assembly/test/tools/CapabilityResolverTest.kt
plugin/standard/settings/src/SearchSettings.kt
plugin/standard/settings/test/SearchSettingsTest.kt
plugin/tool/search/src/WebSearchTool.kt
plugin/model/adapters/src/search/DeepSeekSearchProvider.kt
plugin/model/adapters/test/search/DeepSeekSearchProviderTest.kt
plugin/harness/agent-company/jvm/test/chief/ChiefSearchCapabilityTest.kt
dev/checks/plugin/tool/search/search-contract.mjs
dev/checks/integration/search-capability/
docs/plugin/tool/search.md
```

运行时 API 不依赖 HTTP、settings、具体模型或平台；模型适配器不拥有角色／工具开关；搜索适配器不导入语音实现；Harness 不访问语音凭据字段。源码和真实字节码边界一起检查，既要拒绝反向依赖，也要有正常装配能通过的正例。具体 API 层路径迁移需同步已有引用和归属测试，不以重复编译原类维持兼容。

## 配置升级

新增搜索设置需要版本化迁移，同时处理 `AppSettings`、`LibrarySettings`、发行默认、设置草稿／保存回执以及共享设置协议中的严格字段校验。只在 UI 增加一个字段，会让旧记录无法解码。迁移应可重复、原子保存并读回，失败时保留原记录。

旧顶层 `apiKey` 继续作为语音历史字段解码，不再用于搜索。没有明确来源证明的旧 key 不自动迁到搜索，也不自动复制 Chief 或 Staff 的当前模型 key。迁移后显示需要选择搜索服务／账户，提供明确的兼容账户复用选项；这个一次性配置选择与每次运行都询问不同。

第一版将搜索开关、默认绑定、角色覆盖及凭据引用一起保存在执行主机的受保护设备设置中，不加入普通偏好同步，也不将原始密钥混入能力快照或工具参数。引用带宿主身份，远程执行只解析执行宿主的记录，另一台设备上的同名引用不能被替代使用。手机通过宿主执行搜索时只获得当前就绪事实与调用结果。若未来明确支持跨设备同步搜索账户，应另行定义受保护记录的同步协议；手机本地搜索也需要独立的本地绑定和明确的执行位置。

角色默认升级同样区分随包默认和用户主动禁用。新的 Chief 编译上限允许搜索，不等于覆盖用户旧的显式拒绝。可识别的未修改旧默认按版本迁移；不能识别来源时保留配置并解释待配置原因。旧任务恢复时重新核验当前策略，不凭历史工具清单获得新权限。

## 验收矩阵与发布门禁

| 编号 | 必须验证的行为及关键反例 |
| --- | --- |
| SE01 凭据隔离 | 语音、Chief、Staff、搜索使用 4 个不同哨兵；实际搜索 HTTP 只能收到被显式绑定的搜索哨兵。语音 key 为空或改变不影响已配置搜索，只有语音 key 不能启用搜索。 |
| SE02 提供方独立 | 聊天模型在 DeepSeek／ChatGPT／Dsh 间切换，显式搜索绑定不变；不支持的搜索 provider 不回落到 DeepSeek。伪兼容地址、跨站重定向、错误凭据绑定均不能收到不属于它的 key。 |
| SE03 真实阶段注册 | Chief 规划、监督、汇报、执行、直接咨询以及 Staff 执行分别经过生产入口；检查实际模型请求的声明、真实执行和下一轮回执。不能只测手工拼出的 registry。 |
| SE04 策略矩阵 | 编译上限、用户配置、全局开关、工作区 denyTools、插件安装状态组合；未授权明确拒绝，正常组合确实能调用；提供方明确声明无需凭据时可以合法调用。Assistant 和管理工具的既有权限保持原意。 |
| SE05 动态变化 | 声明后换服务、换端点、轮换 key、卸载插件、撤权或重绑；旧句柄在发送前被拒绝，刷新后只使用新绑定。特别保持 SearchBinding 修订和引用 ID 不变、仅更新凭据／端点记录，仍须拒绝旧句柄；无关语音设置变化不影响搜索。另测已发出的请求在取消／撤权后的实际结果。 |
| SE06 错误语义 | 成功、有序来源、零结果、401、403、429、超时、取消、畸形 JSON 分别进入正确结果；错误响应回显哨兵时日志和模型上下文也不能泄露。 |
| SE07 模型收到证据 | 搜索与提交同轮、分页、纠正、重试和重启恢复后，工具调用 ID 与实际结果对应，不丢失、不伪造、不重复把旧结果当新搜索。 |
| SE08 配置迁移 | 无 key、仅语音 key、角色独立 key、显式搜索绑定、用户主动禁用、未知字段与保存失败；重开真实临时库保持值、版本及来源，不覆盖旧记录。 |
| SE09 双端一致 | 电脑设置、手机配对目录、Chief 咨询模型代理和实际远程调用均来自同一角色／阶段／工作区绑定；伪造角色与旧设备代次拒绝。断线、旧缓存、主机换绑不虚报可用，异机同名凭据引用不会绑定错误账户，手机拿不到主机密钥。 |
| SE10 装配完整 | 默认配置、插件描述、角色文档、运行时 factory 和真正请求中的工具集合对照；故意删除 Chief 某阶段注册或替换成空目录，测试必须失败。 |
| SE11 模块边界 | 实际编译及字节码扫描拒绝工具依赖语音、Harness 取原始密钥、API 依赖 HTTP 或平台；正常模块组合通过。 |
| SE12 发布组成 | 发布候选实际包含搜索适配器、默认资源、设置迁移和测试入口；新安装与旧配置升级分别验证。完整验证结果绑定候选源码／产物版本。 |

层内测试验证解析和编解码；关键集成测试使用真实 ChiefOffice／注册目录、脚本化模型网关和隔离 HTTP 服务器，只有外部模型／服务被替换。禁止访问真实搜索账户或生产资料。用录到的真实阶段、服务请求和模型下一轮输入生成 SC trace，接入[通用状态机测试套件](../../../dev/checks/support/model/README.md)。

至少保留四类会被测试拒绝的错误改动：把语音 key 重新接回搜索；绕过解析器手工注册；遗漏 Chief 一个阶段；配置变化后仍使用旧绑定。源码 grep 只作额外约束，不能替代这些行为反例。接口存在、工具名出现、配置显示绿色都不能单独证明搜索链路可用。

模块 JUnit 和跨模块搜索契约统一接入 `verifyRelease`。测试正文、fixture 和计数随交付封存；新增能力的正例与权限拒绝反例必须同时通过，不允许通过删除用例、添加 skip 或放宽断言发版。公开服务的账户是否实际授权需以部署环境的真实调用结果说明，隔离 HTTP 通过不冒充线上认证成功。

## 真实装配测试的落点

`ModelHarnessChiefContract` 通过 `ChiefResponseTools.request` 手工提供卡片 registry，能验证工具循环，却不能证明 ChiefOffice 正确装配了搜索。`AssistantWorkspaceReadContract` 和 `PhoneStaffDirectoryContract` 已有真实 ChiefOffice、临时账本和配对认证夹具，但当前网关直接拒绝模型与搜索调用，只证明读取没有触发执行。复用这些布置时必须真正驱动生产执行路径。

SE01、SE03 应从 `office.submit` 开始，由脚本化 ChatGateway 提交单节点计划，分别指定 `actor=staff` 和 `actor=chief`；生产调度器、catalog、ToolRegistry 继续运行，只在搜索外部端口收集哨兵和请求。仅有语音凭据且没有搜索绑定时，搜索服务不得收到语音哨兵。另从实际发往模型的请求中读取规划、监督、汇报各阶段的声明，并验证调用结果进入下一轮。手机案例还要经过真实配对模型代理及工具执行授权。

新 SearchBinding 的合法绑定正例、完整可用性原因和凭据版本竞争测试需要接口落地后接入生产工厂；现在手写一个模拟解析器，不能证明这些要求已经满足。名为搜索的既有卡片查找测试也不能计入网页搜索覆盖。

## 已运行的协议回归

新增 [DeepSeekSearchProtocolTest](../../../plugin/model/adapters/test/search/DeepSeekSearchProtocolTest.kt)，使用真实 `DeepSeekSearchApi`、`DeepSeekHttp` 与本地 HTTP 服务。独立编译当前适配器模块后运行 5 项，3 项通过、2 项失败、0 跳过，5 次请求均核对了实际方法、端点、认证哨兵和响应发送。

| 场景 | 当前结果 |
| --- | --- |
| `200` 且 `results` 是空数组 | 通过：成功但无结果，SC05 |
| `200` 且包含合法结果 | 通过：返回实际标题、URL 和摘要，SC04 |
| HTTP 401 | 通过：保留明确的 HTTP 错误，SC06 |
| `200 {}` | 失败：实际返回 `Success([])`，应拒绝缺少结果字段，SC06 |
| `200` 且 `results` 不是数组 | 失败：实际返回 `Success([])`，应拒绝协议错误，SC06 |

证据在 `D:/Reduction-review/search-capability-20261130/protocol-tests/`，包括命令、源码及依赖摘要、JUnit 日志和初次部分源码编译的基础设施失败记录。最终输入前后摘要一致。该测试证明两处响应错误被误判为空结果，不代表凭据绑定、Chief 全阶段或手机链路已完成验收。运行未调用真实搜索账户、用户资料或共享 Gradle。
