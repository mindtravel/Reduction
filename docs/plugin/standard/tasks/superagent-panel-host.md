# 原 SuperAgent panel 的宿主入口

本实现使用固定上游 App 及业务组件。新增代码只负责挂载、原生请求传输、宿主能力和显示适配。原始源码与 MIT 放在独立 upstream 目录并逐文件固定摘要；显示适配在构建时生成，原文件不改写。旧手写管理模块保留为未验收候选，不参与此 panel 的业务处理。

## 原生传输合同

父页面为一个已选择的工作区创建独立 iframe 和 MessageChannel。iframe 就绪后主动握手，父页面核对来源窗口与同源身份后交付端口。iframe 不选择工作区身份：project、workspaceId、workspaceBinding 来自父页面当前目录项，父页面在每个请求中加入。project 是选择的权限目录，即使它与 workspaceId 当前同名，也分别传递并由宿主重新核实。工作区或授权变化后，旧 frame 和通道关闭，旧回复不会转交新 frame。

Desktop 外层为 `/chief/panel`，Phone 使用既有 task transport 的 `panel` 操作。外层请求：

```json
{
  "project": "选择的权限目录",
  "workspaceId": "当前工作区",
  "workspaceBinding": "当前授权代次",
  "method": "PUT",
  "path": "settings/executor",
  "body": "{\"value\":{},\"revision\":1}"
}
```

path 是 `/orchestrator/api/` 后的相对路径及 query，保留原百分号编码；不得是外部 URL、带 fragment 或路径穿越。body 保留原 JSON 文本，无 body 时省略。GET 是读操作，POST/PUT 必须走现有强 control 授权。原业务 body 不添加 origin、scope 或另一套版本字段。

外层回复保留原 HTTP 状态与文本，并返回同一工作区身份：

```json
{
  "workspaceId": "当前工作区",
  "workspaceBinding": "当前授权代次",
  "status": 409,
  "body": "{\"error\":\"Settings changed. Reload before saving.\"}"
}
```

外层可以 HTTP 200 承载此包络；iframe 会得到 status=409 的标准 Response，交给原 api.ts 的 ApiError 分支。空 404 与非空 404、原 code/values/issues、保存后失败都保留原含义。它不是通用网络代理，也不携带私密 bearer。未声明的 Source 能力通过原服务拒绝，不返回假空成功。

## 通道观察状态

```mermaid
stateDiagram-v2
  state "当前工作区通道" as Ready
  state "宿主处理中" as Pending
  state "原响应已返回" as Returned
  state "请求已拒绝" as Refused
  state "通道已关闭" as Closed
  [*] --> Ready
  Ready --> Pending: PH01 原请求进入通道
  Pending --> Returned: PH02 当前身份原响应
  Pending --> Refused: PH03 拒绝过期身份回复
  Ready --> Refused: PH04 拒绝非法方法或路径
  Pending --> Refused: PH05 宿主调用失败
  Ready --> Closed: PH06 关闭空闲通道
  Pending --> Closed: PH07 关闭取消等待
  Returned --> [*]
  Refused --> [*]
  Closed --> [*]
```

这些只描述请求和挂载生命周期。保存、冲突、暂停、提示词历史与预览继续由原 App、draft 和服务决定。

## 能力与构建边界

Session 导航没有现成宿主能力时返回明确错误；不传 no-op 假称已打开。ConfigForm 缺失时传 undefined，使用原组件的只读模式。模型目录保留完整公共条目；ModelField 的角色上下文只决定显示哪一个宿主默认值，不提供第二套模型白名单。

原组件仅有三处构建时显示改写：ModelField 接收角色，评估页传 orchestrator，执行页传 worker。译文仅把默认模型相关的三条 DSH 宿名替换为本机角色默认值；原 locales 文件保留。服务商、模型、推理强度仍用原输入及建议列表，宿主负责使用目标角色的实际配置校验。localReady 不被解释为远端可达。

内置 frame 使用 allow-scripts、allow-same-origin、allow-forms，使原 React 表单能收到 submit 事件；CSP 仍禁止原生表单导航和直接联网。它是固定、可信的应用资产，与不执行脚本的用户 CARD frame 独立。Modal、Tooltip、Toast 仍使用原 document.body portal；宿主只提供外层标题与关闭按钮、单一内容滚动区域。sessionStorage 通过工作区与授权代次前缀隔离原路由和草稿键。

构建使用原 React/React DOM 18.3.1 与 tsdown 0.22.14。本机前端工具包使用实际可用的 pnpm 11.25.0 并单独锁定依赖；上游 package/lock 另存为来源记录，不将本次构建冒充上游完整 typecheck。JSX、业务组件、字典和 CSS 来自固定原源；样式兼容层遵循已确认的表单规范。

最终是否可用，以源码 pin、实际 bundle、原组件加载、HTTP 409/失败/迟到回复回归和真实 native API 回放为准。当前尚不代表完整 25 路 native 服务、真机安装或发布验收。

## 构建与当前验证

在仓库根目录运行：

```sh
pnpm --dir dev/build/superagent-client install --frozen-lockfile --ignore-scripts
node dev/build/superagent-client/build.mjs
node --test tests/plugin/harness/superagent/panel/superagent-panel-build.test.mjs
node tests/plugin/harness/superagent/panel/superagent-panel-contract.mjs --evidence build/reports/superagent-panel
```

构建先核对固定 pin 自身摘要与 116 个原文件，再在内存中应用显示改写，生成浏览器 ESM。目录内的 Git 属性禁止对 upstream 进行换行转换，避免 Windows 的 autocrlf 改变原归档字节。React、React DOM 和 scheduler 一并打包；不加载 DSH ModuleLoader，也不在生产运行 Node 服务。产物目录是 build/generated/superagent-panel，包含运行文件、许可证、source map 和逐项构建摘要。Root 的资源组装负责将这些文件登记到应用资产。

2026-12-01 已完成独立 bundle 与 Chromium 的原 App 加载。测试使用明确标注的合成 API 文本；它核对真实原组件的行为，不证明 Kotlin 存储、远端授权或设备已生效。390 和 1440 像素检查包含当前全部 15 款 active 皮肤、控件实线边框与键盘焦点，以及字面 HTML 不执行。保存用例读取实际发出的两次 PUT：第一次原 revision 收到 409；原 draft 合并远端改动，第二次携带新 revision 与完整块，无额外冲突确认阶段。HTTP 状态、原 query 编码、JSON 文本、Session 不可用提示、跨 scope 回执拒绝和关闭取消等待均有浏览器观察。

PH01–PH07 的轨迹由同目录 contract 交给通用状态机验证；把 PH03 的实际拒绝篡改为返回成功，或移除 PH07，验证必须失败。构建测试另复制隔离源码，验证修改 App、同时篡改 pin、缺少 App 都被拒绝，并比较两次实际构建的字节。旧任务页读取实际 Desktop owner 快照的 10 个场景也已回归。

第一次浏览器保存反例保留在审阅归档：原按钮没有产生 PUT，因为受信 frame 未开放表单事件。修复仅补该 frame 的 allow-forms；没有修改原提交逻辑或用户 CARD 权限。最终验收还需要组装后整个应用入口与真实 native API 回放；原生选择器的系统弹层尚未截取，不能据内嵌页面截图声称其已通过。

同一 contract 可用 `--view-exchanges <目录>` 读取 API 对照测试的 view-36、view-37、view-32 记录。它先核对 actual 与固定上游 expected 完全一致，再把 actual 原样交给原 App。当前这组隔离 SQLite 的概览、设置、来源已经完成 390/1440 回放，settings 的准备命令和目录按实际 JSON 显示。state、models 和动作仍来自显式合成边界；这组纯视图回放不替代 Desktop/Phone 整条请求链的验收。
