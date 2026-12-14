# 插件设置的三个页面（以后）

现在打开设置，顶层仍是「常规」「插件」「作者」三页；插件都在「插件」页里按「全部 / 交互 / 工具 / Agent」分类切换。找搜索服务时在当前插件页展开对应条目；换麦克风时在「插件」页的交互分类里选择。切页不会丢掉刚输入的内容，保存失败也能接着改。

**状态：本页是已授权的目标设计与待实现验收；「官方插件 / 额外插件 / 硬件适配」三页是以后的目标。** 当前应用先保持「常规 / 插件 / 作者」的现状；新增浏览器契约应先报告 RED。本文和夹具不能证明新 UI、宿主接口或服务已接通。

## 页面与操作

以后的目标是把插件拆成三个顶层页面：

- **官方插件**：宿主确认来自官方分发源的软件插件，包括内置能力。官方来源不是角色、工作区或工具调用许可。
- **额外插件**：宿主确认来自额外安装源的软件插件，保留安装、更新和卸载入口。名称含「官方」、图标相似或声明 builtIn 不会改变来源。
- **硬件适配**：设备 adapter、输入选择、连接状态和必要的调试入口；官方和额外设备均在此页。连接、选中或重连不等于授予录音、设备控制或工具执行权。

到那时三者是设置中的三个独立 tab 和独立 tabpanel，沿用「常规」「作者」及已有必要入口；不在同一个插件页放三个分组冒充三页。任一时刻只显示一个 panel。在此之前，顶层保持「常规 / 插件 / 作者」。

导航仍使用 tablist/tab/tabpanel、aria-controls 和 aria-labelledby；选中项可 Tab 到达，左右键/Home/End 在顶层页间移动并更新焦点。390 px 时允许导航换行，禁止整页横向滚动或截断标题。

默认列表为紧凑单列 row：名称、简短状态、主要操作；说明和服务表单按需展开。普通短名称的折叠 row 高 44–104 px，点击区域至少 44 px；长名称允许换行，不以固定高度裁字。禁止每项大图标、大留白、多列卡片墙。

页面标题至少 16 px，状态至少 12 px。状态如「已启用」「未配置」「设备离线」「此设备不支持」，详细原因展开后仍可访问；状态不只靠颜色表达。

三个正式皮肤 handwritten_letter、minimal、classic 都沿用[表单控件规范](../../../archive/plugin/skin/form-controls.md)：纯色背景、1 px 实线、6 px 基础圆角，键盘焦点为 2 px 单圈实线、内偏移 −2 px。按键保留可见键盘焦点，不新增装饰纹理。

## 服务配置与草稿

模型推理与网页搜索、ASR、TTS、Realtime 分别配置，细则见[模型与服务能力配置](../../../archive/plugin/model/service-capabilities.md)。模型继续使用 assistant/orchestrator/worker 各自的配置；独立服务的 serviceId 仅为 search/asr/tts/realtime，不增加共享 model key。服务商相同不代表共用凭据、地址、修订或启用状态。

每个服务独立显示 provider、endpoint、配置状态和原因。模型角色仍使用已有角色选择与配置；搜索不是新增模型角色。Realtime 默认不开启，显式选择后仍须具备本机独立凭据与可用 adapter。

读取只返回 credentialSet 和非秘密配置；密码输入初始为空，已保存时提示「已保存，留空保留」。空输入表示 keep，输入新值表示 replace，显式「清除凭据」只标记 clear 草稿，仍需保存；不得把旧 key、credentialRef 内容或其他角色的 key 填回输入框。

保存以 serviceId、contextId、baseRevision 为范围，只提交该服务完整草稿和明确 credentialAction。保存按钮表示配置写入；页面切换和配置读取也不会自动测试服务、连接 Realtime、启用插件或打开麦克风/摄像头。这些请求必须来自明确的用户操作，保存不改其他服务或角色配置。

只有宿主返回匹配服务、上下文、请求及新 revision 的成功回执和实际保存值，才能显示「已保存」。保存不代表联网可用；未配置、adapter 缺失、不支持能力、离线或权限不足分别说明原因。

每份草稿按 contextId/serviceId 保存，记录本地编辑代次。切页、折叠、目录刷新和旧列表响应不能重建并覆盖表单；保存中的新编辑也不能被旧保存响应清掉。

冲突或失败保留原稿并显示「未保存」及原因。明确「放弃修改」才以当前已确认值还原；库/宿主上下文切换必须隔离旧草稿并提示，禁止将旧稿自动提交到新上下文。

## 硬件页的既有规则

保留当前 Windows 麦克风接口的「读取—选择—读回确认」。选中设备暂时离线时仍保留其身份与离线状态，不偷偷切换 system；刷新或重连只更新可用性。

设备选择失败或读回不一致明确显示未确认，不显示已保存。重连不自动开启录音、摄像头、设备工具或另一个 adapter；既有权限、独占组、撤销和用户明确操作继续生效。

手机耳机路由及录音恢复策略由音频模块负责；此页仅展示适配状态，不能用 UI 类别替代设备占用协调。

## 模块责任

| 当前入口 | 本轮建议责任 |
| --- | --- |
| [settings-pages.js](../../../../plugin/standard/settings/ui/settings-pages.js) | 三个顶层页与键盘导航，按页触发读取，不持有秘密。 |
| [tool-plugins.js](../../../../plugin/standard/settings/ui/tool-plugins.js) | 根据宿主可信快照渲染 row、维护独立草稿和保存回执；不按 id/mark 猜来源。 |
| [settings-pages.css](../../../../plugin/standard/settings/ui/settings-pages.css) | 紧凑 row、换行导航、三皮肤表单；不改变授权逻辑。 |
| 现有插件目录与安装宿主 | 给出可信来源、adapter 类型、运行状态；扩展包自报字段不可提升来源。 |
| 各服务 adapter 与凭据存储 | 校验地址/能力，原子保存绑定与修订，读取仅给脱敏状态。 |
| [统一工具访问](../../../archive/plugin/harness/tool-access.md) | Manifest、Registry、角色及工作区授权；UI 开关不能绕过逐次校验。 |

## 浏览器宿主契约

以下是验收夹具约定的**待实现接口**，不是当前生产能力。命名可在宿主接线时统一调整，但必须同步文档与 fixture；不能删掉分类、草稿、回执和隔离反例来消除 RED。

目录复用桌面 POST `/chief/tool-plugins`、手机 `capabilitySettings(JSON)`，请求 `{action:"catalog-v2"}`。响应为 `{schema:2,contextId,revision,plugins}`；每项含 id/name/description/mark/kind/enabled/installSource/serviceIds，installSource 由宿主确认，只有 official/extra 可归入软件页，kind=device 归硬件页。

缺少或未知来源的条目显示来源待确认并禁用敏感操作，不能默认官方。测试伪造「官方」名称但可信来源为 extra 的软件，以及来源为 extra 的 device；两者必须分别进入额外页、硬件页。

服务接口暂定桌面 POST `/chief/service-settings`、手机 `serviceSettings(JSON)`；read 请求 `{action:"read",serviceId}`，save 请求 `{action:"save",requestId,contextId,serviceId,baseRevision,provider,endpoint,credentialAction,credential?}`。

read 返回 `{ok:true,contextId,service}`。service 含 serviceId/capability/provider/endpoint/revision/credentialSet/status/reason/scope；capability 的搜索值为 search，web_search 是工具 id，webSearchEnabled 是 legacy 设置名。可附带不透明 credentialRef，但不返回 key；成功 save 额外返回匹配 requestId 的 receipt。错误返回 `{ok:false,code,message}`，冲突不能伪装成功；credential 仅 replace 时发送，不透明引用不填入网页密码框。

语义验收保留 data-tool-plugin。三页 panel 使用 data-plugin-page=official/extra/hardware；每个配置 details 使用 data-service-id、data-service-state，字段 name=provider/endpoint/credential；按钮 data-service-save/discard/clear/retry，状态 data-service-status。多服务插件可在 row 的折叠详情内放子配置；测试实际点击祖先 summary 展开。这些是可访问 UI 的稳定观察点，不是测试替代 UI。

目录页提供 data-plugin-refresh 和 data-plugin-status，data-plugin-state 取 Reading/Ready/Failed，测试等待响应已消费后再核对草稿；空列表显示明确空态，失败显示重试，不能把失败当空列表或沿用「已确认」。各异步读写须关联上下文及请求代次，迟到响应只可更新仍匹配的事实。

## 服务编辑状态机

下图针对一份服务草稿，初态为关闭。记录状态来自实际 DOM 或宿主调用时的 DOM；不从图自动生成通过轨迹。目录刷新和设备事件另以真实可见结果验收。

```mermaid
%%{init: {"layout":"dagre","state":{"nodeSpacing":140,"rankSpacing":140,"useMaxWidth":false}}}%%
stateDiagram-v2
    direction LR
    state "配置关闭" as Closed
    state "正在读取" as Reading
    state "已确认配置" as Ready
    state "未保存草稿" as Dirty
    state "正在保存" as Saving
    state "读取失败" as Failed
    [*] --> Closed
    Closed --> Reading: PP01 展开读取配置
    Reading --> Ready: PP02 读到当前绑定
    Reading --> Failed: PP03 读取失败
    Failed --> Reading: PP04 重试读取
    Ready --> Dirty: PP05 编辑当前服务
    Dirty --> Dirty: PP06 切页再返回保稿<br/>PP07 迟到列表不覆盖草稿
    Dirty --> Saving: PP08 提交当前草稿
    Saving --> Ready: PP09 匹配回执确认保存
    Saving --> Dirty: PP10 失败或冲突保稿<br/>PP13 新编辑隔离旧保存回执
    Dirty --> Ready: PP11 明确放弃修改
    Ready --> Closed: PP12 折叠配置
```

PP08 冻结提交代次；PP09 仅适用于当前草稿仍是该代次。本设计允许保存期间继续编辑，返回旧回执时走 PP13，仍保留新稿并标为未保存；任何旧上下文或错误 requestId 的回执都不能清除草稿。

## 验收与实现顺序

先补宿主可信目录和独立服务快照，再拆三页与紧凑 row，接入每服务草稿/回执，最后接回硬件状态与现有操作。保留原有插件生命周期、模型角色、Mika、隐私和设备授权测试。

新增[真实浏览器契约](../../../../dev/checks/plugin/standard/ui/plugin-pages-contract.mjs)使用 openPreview()，运行生产 HTML/JS/CSS；只替换宿主接口数据，不插入自制三页或替代表单。

从仓库根运行：`node dev/checks/plugin/standard/ui/plugin-pages-contract.mjs --evidence D:/Reduction-review/tool-access-refactor-20261130/ui-pages`。证据目录可换成调用者的隔离目录；每次创建唯一子目录，不能覆盖旧回执。

验收矩阵为 390×844 和 1280×900，各覆盖三个正式皮肤。检查标题、互斥可见 panel、分类隔离、紧凑折叠行、无横溢、真实 Tab 焦点；保存语义另测成功/失败/冲突、独立服务、秘密不回显、迟到列表及保存响应、离线设备与重连。

空列表必须说明「暂无」，目录/服务读取失败必须给可操作重试；新服务缺配置明确说明原因。测试监视实际 host 请求和持久状态，任何真实媒体访问、意外外网或独立服务串写都失败。

报告区分 PASS、PRODUCT_RED、BLOCKED 和 HARNESS_ERROR；依赖三页的检查在三页缺失时 BLOCKED，整体仍 RED。状态图可解析不等于行为覆盖，未观察的边逐项列出。退出码 0 仅全通过，1 为产品 RED，2 为夹具/源漂移错误。

实现后须用冻结测试重跑并提交源码摘要、实际 host 回执、两宽度/三皮肤截图与状态边覆盖。浏览器替身通过后仍需平台宿主接线检查；不能据此宣称真实服务请求或硬件已验证。
