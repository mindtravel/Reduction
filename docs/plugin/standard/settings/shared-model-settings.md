# 多端共享的模型设置

在手机或电脑上选择 Assistant、orchestrator、worker 的服务、模型和 API 配置，保存后会写入同一份个人资料库。API 地址、保存的密钥及供应商选项一并加密同步。其他已授权设备收到同步后使用同一份配置。

三个角色共用一套设置页面。配置来自资料库；当前设备能否执行该模型，由本机能力、环境授权和已配对执行通道决定。配置完整不等于已经联网调用成功。

## 编辑与保存

~~~mermaid
stateDiagram-v2
    direction LR
    state "尚未打开" as Closed
    state "读取配置" as Reading
    state "已读配置" as Ready
    state "编辑草稿" as Editing
    state "保存与读回" as Saving
    state "版本冲突" as Conflict
    state "当前不可保存" as Unavailable
    [*] --> Closed
    Closed --> Reading: GM01 打开模型设置
    Reading --> Ready: GM02 读取共享配置
    Reading --> Unavailable: GM03 读取失败
    Ready --> Editing: GM04 编辑任一角色
    Editing --> Saving: GM05 提交原始快照
    Saving --> Ready: GM06 提交并读回
    Saving --> Editing: GM07 保存失败保稿
    Saving --> Conflict: GM08 配置版本冲突
    Ready --> Unavailable: GM09 资料库已变化
    Editing --> Unavailable: GM10 资料库已变化
    Saving --> Unavailable: GM11 资料库已变化
    Conflict --> Reading: GM12 重新读取
    Unavailable --> Reading: GM13 重新读取
    Ready --> Reading: GM14 主动刷新
    Editing --> Reading: GM18 重新读取并放弃本页修改
    Editing --> Closed: GM15 放弃本页修改
    Conflict --> Closed: GM16 放弃冲突草稿
    Unavailable --> Closed: GM17 放弃未确认草稿
~~~

配置及其资料库范围、角色版本必须在同一次读取中取得。保存携带原始快照，提交时复核资料库和角色版本；切换资料库后，旧草稿和迟到结果不能把密钥写入新的资料库。读取失败不能用默认值覆盖已有配置。

读取或保存期间禁用放弃操作。编辑、冲突或不可用状态允许本地“放弃本页修改”，只清除该页草稿与未确认结果的观察状态，不写资料库、不取消已发送的提交，也不推断提交是否成功；下次打开重新读取实际配置。

保存成功以实际持久化读回为准。失败保留草稿并返回稳定错误码，日志与错误文案不带配置值。角色各自作为完整配置单元处理，避免将一个版本的 API 地址与另一个版本的密钥拼接。不同角色的独立修改可以合并。

## 同步状态

本机保存成功后，页面区分本机保存、等待同步、对端确认、存在冲突和暂不可用。只有实际同步回执确认当前配置摘要，才能显示已同步；连接灯和保存布尔值不能替代该证据。

不同设备同时修改同一角色时，保留完整的当前配置和加密冲突候选，明确显示待处理冲突。选择冲突版本时仍检查当前资料库和角色版本。断线或丢回执后可按原同步记录恢复，不清空已有配置。

同步事务、角色版本、加密冲突记录及状态证据见[模型设置加密同步](../../../data/sync/model-settings.md)。

## 配置与凭据归属

三角色的服务选择、模型 ID、API 地址、保存的 API 密钥和供应商选项由个人资料库拥有。本机使用已有设置密钥保护落盘数据；通过已认证的加密资料库通道同步，接收端用自己的设置密钥重新封装。普通快照、公共导出和日志不包含模型密钥。

工具授权、设备绑定和 CLI 登录状态仍由各设备管理，不因选择同一模型而自动授权。系统环境凭据属于运行时来源，不应在保存其他无关设置时被意外写入共享配置。

本机未安装某个提供方时，已有配置仍可显示、保留和同步；实际执行前由宿主按当前能力核验。本机表单不能伪称其他设备已经联网验证。

## 旧配置与验收

迁移保留原设备密文，提取已有有效模型配置到尚未建立的共享角色。空新设备不能用默认值覆盖资料库已有模型。旧的电脑专用 orchestrator 选择覆盖不再作为有效配置来源；已知退役字段 pcProject 按既有升级规则在内存中忽略，其他未知字段和坏密文仍拒绝覆盖。

验收覆盖三个角色在两端及第三副本间的传播、地址与密钥原子性、断线重试、同角色冲突及解决、不同角色并发、旧记录迁移、缺失提供方、资料库切换，以及密钥不进入明文快照和日志。网页验证真实保存读回和同步状态，Android 与桌面验证各自实际密钥绑定。

## 明确选择冲突配置

查看冲突才读取完整候选；状态摘要仅包含无密钥的版本信息。选择当前配置或某个完整候选时，再检查资料库、角色版本与候选身份。成功仅替换该角色的草稿、原始版本和已保存基线，其他角色及普通设置的未保存内容保留。

~~~mermaid
stateDiagram-v2
    direction LR
    state "未查看候选" as Closed
    state "读取候选" as Reading
    state "核对完整配置" as Choosing
    state "提交选择" as Resolving
    state "需重新核对" as Unavailable
    [*] --> Closed
    Closed --> Reading: GC01 查看冲突
    Reading --> Choosing: GC02 读回完整候选
    Reading --> Unavailable: GC03 读取失败
    Choosing --> Resolving: GC04 明确选择完整配置
    Resolving --> Closed: GC05 提交并读回目标角色
    Resolving --> Unavailable: GC06 解决失败
    Unavailable --> Reading: GC07 重新读取候选
    Choosing --> Closed: GC08 放弃本次选择
    Unavailable --> Closed: GC12 关闭未确认的候选视图
    Reading --> Unavailable: GC09 资料库已变化
    Choosing --> Unavailable: GC10 资料库已变化
    Resolving --> Unavailable: GC11 资料库已变化
~~~

读取或提交期间禁用关闭和 Escape。失败后可以关闭候选视图，主表草稿保留；关闭视图不代表撤销已提交的选择，也不能把未知结果标为成功。读取候选本身不写入配置。迟到、串库、过期版本、已失效候选或损坏回执不能成为成功。密钥以密码字段遮蔽，仅由用户明确查看；候选和保存回执不写入日志或本地明文缓存。

## 保存与同步的状态

初态 Local。每个角色单独保存完整配置，并在同一数据库事务检查资料库身份与该角色的版本；不同角色可以各自修改。旧草稿、同角色并发修改或未解决冲突拒绝保存，页面保留草稿。读取错误不会变成默认值。

```mermaid
%%{init: {"state":{"nodeSpacing":180,"rankSpacing":180}}}%%
stateDiagram-v2
    direction LR
    state "本机配置" as Local
    state "对端已确认" as Synced
    state "整角色冲突" as Conflict
    state "原记录不可读" as Unavailable
    state "个人库已切换" as Switched
    [*] --> Local
    Switched --> [*]
    Local --> Local: SC01 保存角色<br/>SC07 提取旧配置<br/>SC08 保留执行环境边界
    Local --> Synced: SC02 双库确认
    Synced --> Synced: SC03 拒绝过期草稿<br/>SC13 拒绝过期冲突选择
    Synced --> Conflict: SC04 离线同角色冲突
    Conflict --> Conflict: SC05 拒绝未解决冲突<br/>SC12 显式读取整份候选
    Conflict --> Synced: SC06 选择整份配置并同步
    Local --> Unavailable: SC09 读取损坏记录
    Unavailable --> Unavailable: SC10 拒绝覆盖损坏记录
    Local --> Switched: SC11 拒绝提交后切库回执
```

旧 device/portable/chiefChoices 只在新角色记录尚空时提取。新设备加载或无关保存不会写入默认角色。旧 device 密文在第一次移除模型字段前原样归档；旧 orchestrator 密文保留，但不再覆盖运行时选择。未知结构、解密错误和缺少配套旧设备记录均保留原件并拒绝覆盖。退休 pcProject 只在内存解码时忽略。

loadSettings 同事务返回设置、settingsContext（libraryId、roleRevisions）和 modelSettings.roles 的无密钥状态。saveSettings 仍接收 original 与 settings，使用 original 的上下文拒绝串库，成功返回 version:1、ok:true 与实际读回 settings；失败返回 version:1、ok:false、稳定 code 和固定 message，不返回设置、输入值或异常内容。只有表单明确修改的角色参与版本检查。配置表单和编辑合并只用持久配置；宿主环境变量仅供本机执行，不能注入共享角色表单，也不会在普通保存时写入共享记录。CLI 登录缓存不参与同步。保存及回执在同一事务读回，并在提交观察者完成后复核库身份；提交后若库已切换，返回 library_changed，不返回另一库的成功设置。

生产入口为 LibrarySettings、DesktopSettings 和 Android SettingsRepository。SharedModelSettingsContract 使用真实 SQLite、生产保存入口及 SealedPersonalExchange，逐边核对配置、保存拒绝后的持久化、未知提供方和加密载荷。对应状态回归在 dev/checks/plugin/standard/settings/shared-model-settings.mjs。


用户在角色冲突提示中明确打开候选后，modelSettingsConflict 的 read 模式才返回当前完整配置和完整候选；平常的 modelSettings 状态摘要不包含密钥。read 和 resolve 都校验 settingsContext 的库身份及该角色版本。resolve 必须提供 candidateId：字符串表示选择对应整份候选，null 表示明确保留当前整份配置。选择后返回标准保存回执，其他角色的配置不变；页面重新绑定该角色的原值，并保留其他角色及普通偏好的草稿。旧版本、错误资料库和已消失的候选均拒绝提交。

请求为 {mode,role,settingsContext} 或 {mode:"resolve",role,candidateId,settingsContext}。read 成功返回 version、ok、role、current{id:null,configuration}、candidates[{id,configuration}] 和同事务 settingsContext；resolve 返回 version、ok 和实际 settings。两个入口的失败都沿用去敏 code/message 回执。
