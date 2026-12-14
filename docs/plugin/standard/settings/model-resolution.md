# 模型配置与发送路径

在设置中填写模型地址时，页面立即展示这份草稿能否使用本机模型，或需要经配对电脑发送。草稿不保存凭据，也不建立连接。页面、聊天发送和电脑端可用模型目录调用同一解析器；发出请求时仍检查最新设置、插件启用状态和配对授权。

## 状态机

```mermaid
stateDiagram-v2
    state "本机配置可用" as Local
    state "配对电脑匹配" as Paired
    state "发送时核验配对电脑" as Check
    state "当前不可用" as Unavailable
    [*] --> Unavailable
    Unavailable --> Local: MR01 补齐本机配置
    Unavailable --> Paired: MR02 收到匹配的配对角色
    Unavailable --> Check: MR03 配对通道存在但目录待核验
    Unavailable --> Unavailable: MR04 缺配置或目录不匹配
    Local --> Unavailable: MR05 清空凭据或模型
    Paired --> Unavailable: MR06 配对撤销或模型改变
    Check --> Paired: MR07 收到匹配的最新目录
    Unavailable --> Local: MR08 配置无需密钥的兼容服务
```

MR01 核对提供方目录、基础地址、模型和凭据要求；私有兼容地址按目录规定允许无密钥。MR02 必须同时匹配角色、插件和模型，worker 不走手机转发。MR03 只表示可发起核验，不证明已授权执行。MR04 包含无效地址、空白输入及远端角色不匹配。

## 唯一归属与证据

模型模块的 ModelProfileResolver 拥有这些规则。平台只提供提供方目录预设和配对事实；网页通过 resolveModelProfile 查询草稿，返回值不含 API 密钥。RoleModelProfile、PairedApiModel、电脑提供方目录使用同一解析结果。页面的缓存或提示不能代替请求开始及每轮推理的授权检查。

回归从解析器的实际返回和桥接请求观察 MR 边，覆盖正常配置、缺凭据、畸形 URL、未知插件、配对撤销、目录迟到和草稿变化。UI 不能在宿主不可达时自行复制就绪规则。

发送入口每次用本机已记录的配对事实重新解析。缓存目录明确不匹配或本机配对已移除时，不创建远端引擎；目录未知时允许发送阶段核验。缓存不证明服务器仍授权，真实撤权由电脑端 withAuthorization/checkCurrent 逐轮检查。ConversationHistoryTest 同时读设置预览回执并真正提交对话，验证注入事实改变时两处结论一致；远端授权另外由 PairedApiModelContract 验证。


## 模块与资源归属

用户保存设置、同步个人偏好和重新打开页面时，仍走同一份设置解码、合并与事务代码。本次拆分只改变源码和构建归属，不改变 JSON 字段、加密上下文或提交点；MR01–MR08 的判断仍由模型模块的 ModelProfileResolver 决定。

| 内容 | 唯一所有者 |
| --- | --- |
| AppSettings、ReleaseSettings、SettingsEdit、SettingsGateway、LibrarySettings、SettingsCipher | plugin/standard/settings |
| 角色模型、解析器、模型选择和提供方预设解析 | plugin/model/support |
| 工具、设备和隐私包的安装事实及选择存储接口 | runtime/loading |
| AgentDirectory 目录授权值与目录范围计算 | runtime/permissions |
| release/settings.json | settings 的 bundleReleaseDefaults |
| release/model-plugins.json | model/adapters 的 bundleModelCatalog |

CapabilityPackages 只依赖 CapabilityPackagePreferences 的工具、设备和隐私包声明、选择读写与配置回执核验接口。LibrarySettings 实现这个接口并保留原个人库事务；加载器不再引用完整设置对象。插件配置回执的摘要与诊断事件仍由 loading 的共同实现生成，设置模块仅提供自己的提交和回读证据。

```mermaid
flowchart LR
    Host[平台与显式宿主装配] --> Settings[标准 settings]
    Settings --> Loading[安装目录与包存储接口]
    Settings --> Permissions[目录授权值]
    Settings --> Data[个人库事务]
    Loading --> API[通用 runtime API]
    Model[模型适配器] --> API
    Harness[通用会话生命周期] --> API
```

通用 runtime/api、模型适配器和会话生命周期不依赖角色设置。直接读取设置的标准插件及具体业务 Harness 显式声明 settings 依赖。两个发布资源分别随各自模块打包，不能通过重复源码根或重复资源掩盖依赖问题。

模块测试读取实际 classpath 中的两份发布资源并拒绝重复来源；ModelProfileResolverTest 使用同一份浏览器夹具并输出 MR 状态观察。Gradle 明确登记解析脚本、夹具和本文作为测试输入。原设置、聊天、包安装与事务测试继续位于 dev/checks/integration/application，保留原断言。
