# 固定上游 client 直接复用：只读核查

优先验证的路线是：以固定上游 `App` 或 `SettingsPage` 为 UI，增加宿主入口和传输边界。源码已经提供普通 React 组件与独立控件，不需要再手写一套草稿、确认、预览、保存条和历史交互。当前证据支持这条路线的静态可行性，**尚未证明独立 bundle、Reduction 嵌入或 Android WebView 已经可用**。

本轮遵守“先写文档，暂不实现”：只读取源码与现有合同，解析 import 图，写 review 和 JSON。没有安装依赖、构建 client、运行浏览器业务回归或启动 Gradle。此前 `superagent-management.js`、`superagent-management-draft.js`、`superagent-management-fields.js`、`superagent-management.css` 继续保留为未验收候选，不作为既定产品路线；已有差分和红灯保留。

## 已核实的入口与依赖

基准为 `8c32a9dc5d72c033816c6a8110b37f40cf94fba4`。本地下载回执记录 GitHub codeload URL、847301 字节及 archive SHA-256 `86b85ab27de52998833b38e5cbe9489cf2dd5e43cdd610a60547edf5ea9fc4d1`。依赖结论来自 Babel AST 的 runtime/type-only import 区分，而非只看 package.json。

| 入口 | 静态运行时闭包文件数 | 外部运行时 import | 实际含义 |
| --- | ---: | --- | --- |
| `src/client/index.tsx` | 35 | react、react-dom | DSH 插件入口，仍会通过 ctx 注册槽位并打开 DSH Session |
| `src/client/app.tsx` | 33 | react、react-dom | 导出普通 App，含整 panel 的导航、搜索、各业务页 |
| `src/client/settings.tsx` | 24 | react、react-dom | 原 SettingsPage，可复用来源、评估、执行、提示词、部署分组 |
| `src/client/prompts.tsx` | 14 | react、react-dom | 原 PromptsPage，连同草稿、完整预览、比较及历史 |

这里包含 `client.css?raw`，未经 tree shaking，同模块中未使用的 exports 也计入闭包。独立入口还需 React DOM 的 createRoot、JSX 编译隐含的 react/jsx-runtime，以及语言词典；不能把上述数量当成最终产物大小。静态图未发现无法解析的相对导入，也未发现 Node 或 DSH SDK 的运行时裸导入。**DSH 类型依赖仍存在**：完整 TypeScript typecheck 会读取 session-controller、ConfigForm、Plugin Manager、Translate 等类型，不能因此宣称所有 DSH 开发依赖都可删除。

主要源码证据：

- [index.tsx:31](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/index.tsx#L31) 的 Mounted 调用 ctx.sessions、ctx.uiWorkspace；apply 在第 50 行注册 main/sidebar/plugin-config 槽位。
- [app.tsx:172](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/app.tsx#L172) 的 App 只接收 t、openSession、deploymentForm 三个宿主属性。
- [上游 panel fixture](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/tests/fixtures/panel.tsx#L19) 已直接 createRoot/render App，没有走 Cordis 入口。这是源码里的测试设计证据，本轮没有运行这组测试。
- [controls.tsx](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/controls.tsx#L1) 明确将控件设计为 context-free，依赖 React、React DOM 和 DSW 样式 token，没有调用私有 DSH 控件包。

## 哪些可以保留原源码

| 模块 | 建议保留的部分 | 前置条件或边界 |
| --- | --- | --- |
| draft.tsx、prompt-config.ts | reducer、merge3、sessionStorage 草稿、保存条、lineDiff、历史载入与默认覆盖操作 | 不另造 Conflict phase；为多工作区验证存储键与卸载行为 |
| prompts.tsx | 编辑、自动预览、与已保存/默认比较、复制、历史和 Session 版本列表 | 原 PromptsView 和错误语义必须完整对应 |
| controls.tsx、widgets.tsx、markdown.ts | 控件、Modal、确认、焦点、Tooltip、文本呈现 | document.body portal 要有正确的文档边界；宿主样式与 Clipboard 能力待验证 |
| settings.tsx、source.tsx、eval.tsx、execution.tsx | 设置分组和基于 Source 元数据的表单 | 完整块值、真实 Source 能力、历史与同步接口；模型默认值有下述平台差异 |
| app.tsx、route.ts、provider.tsx | 整 panel 导航、搜索、上下文、串行轮询、重启观察 | 原 25 路 API 与宿主 Session 导航；固定 API 地址需挂接 |
| overview/thread/ticket/trigger/rows/marks | 原工作流页面与记录呈现 | 当前 Core 数据需要原视图合同，不能用旧 Chief 计数或空列表填充 |

原提示词历史页已经显示 `view.sessions`：见 [prompts.tsx:289](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/prompts.tsx#L289)，中文词条为“Session 最近使用的版本”。因此无需新建一个“保存即激活”的版本面板。原生的 running 是独立事实，不能把最近请求版本解释为当前正在运行。

## 原构建产物不能直接嵌入的原因

[tsdown.config.ts](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/tsdown.config.ts) 的 client 构建：

1. 入口是 DSH 的 `src/client/index.tsx`。
2. 输出 browser CJS，并包在 `window.__ModuleLoader__.load({id, factory})` 中。
3. React、react/jsx-runtime、react-dom 被设为 neverBundle，由 DSH loader 提供。
4. 原配置自带 `?raw` 插件，把 CSS 读成字符串；provider 在文档内注入 style。

所以不能把原 `lib/client.js` 加一条 script 标签就宣布可用。优先使用一个新的宿主 bootstrap 直接挂载原 App，保留业务模块；不要为了运行 index.apply 去搭一套假 slots、假 sessions 或假 ConfigForm。原 index 可以保留归档，其 DSH 注册职责不在 Reduction 中执行。

包定义锁定 React/React DOM 18.3.1、tsdown 0.22.14、TypeScript 6.0.3、Vitest 4.1.8、pnpm 11.7.0；Node 要求 `^22.19.0 || >=24.0.0`。这是 manifest 声明，不是本轮已经安装或通过的工具链。

## 宿主 API 挂接不能只改 URL

[client/api.ts:35](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/api.ts#L35) 固定调用 `/orchestrator/api/...`，带 `x-orchestrator-request: 1`；它依赖真实 HTTP 状态和响应体：409 触发重新读取与三路合并，404 非空体表示记录缺失，空 404 或网络失败表示宿主不可达。

可选择在宿主提供原路径，或在 api.ts 的 fetch 边界增加很小的 transport 注入点。保留 ApiError、caller、usePoll 和业务组件。宿主负责将每次请求绑定到当前工作区/授权代次，复用已有 Desktop/Phone 授权入口；这个页面标记不是凭据，不能给 iframe 私密 bearer 来绕过授权。授权变化时销毁旧挂载与请求通道，不能把迟到结果交给新工作区。

现有 `management` 的 200 业务错误包络不能原封不动交给原 api.ts，否则会被当成成功。适配层要恢复原 HTTP/Response 含义，保留 Core code、values、missing 及安全错误文案。尤其 `modelUnavailable` 的原词条需要 `{error}`；原生为了防泄露会去掉原异常字符串，适配时必须提供安全的公共描述或明确的普通错误响应，不能泄露原异常，也不能留下未替换占位符。

| 原 API 需求 | 与当前原生能力的关系 | 复用时需要处理 |
| --- | --- | --- |
| GET state | 当前聚合管理 read 不等于 StateView | 从真实 Runtime/Store/Session 提供 masterId、paused、setup.machine、load、health；不能填假 ready/0 |
| GET settings、PUT settings/:block、POST executor/pause | 已有 RuntimeSettings 与管理动作 | 原样整块 value/revision；pause 保持独立；返回原保存含义 |
| GET models | 已有公共 ResourceModelCatalog | 保留合法公共元数据；处理双角色默认值差异，不另造可用性白名单 |
| GET/PUT prompts、POST prompts/preview | 已有 RuntimePrompts/RuntimeServices 和管理动作 | 按原 PromptsView 拍平 DTO，保留 baseRevision、pending、next-request、原预览内容 |
| GET policy/history | 当前管理动作未暴露完整原视图 | 需真实配置历史、变化标签和通知记录投影；不能返回假空历史 |
| POST sources/:id/labels、POST policy-sync/:id | 依实际安装 Source 的元数据与端口决定 | 当前 Assistant 没有这些能力，不宣告 GitHub/Feishu 已安装或可同步 |
| POST setup/check | 原型检查 DSH 部署/账户 | 原生检查对象不同，要接真实宿主检查/重启职责或明确不可用 |
| GET overview/search/sources | 整 App 才需要的汇总/搜索视图 | 当前简化任务快照不能替代原定义，数量须与对应列表一致 |
| threads 列表/详情/unsubscribe、triggers requeue | 整 App 的记录与动作 | 对接现有 Core；保持边界和原参数/返回值，不新增 Thread/Ticket 状态 |
| decisions 列表/dismiss、tickets 列表/详情/retry/stop | 整 App 的评估与执行页面 | 补原视图 DTO；停止回执不代替原生进程实际退出证据 |

静态合同共有 25 路，完整清单在附属 JSON。模块级 import 闭包会包含同文件未渲染的 Status 组件，不能据此说 SettingsPage 也会立即请求所有记录列表。

原 `promptsView` 的 `current` 是选中版本，顶层 `revision` 是最新保存版本；当前 native DTO 把它们分为 current/latest 与 selected。正确映射应来自已验证的真实字段：原 current 对应选中版本，顶层 revision 对应 status.revision，history 的 revisions/next_offset、builtIn 的 sections/defaults/parts 等拍平；masterId 必须来自真实 Runtime，不能造一个 UI ID。见 [http.ts:122](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/http.ts#L122)。

## 确实不能原样提供的 DSH 或平台接口

| 边界 | 源码事实 | 处理原则 |
| --- | --- | --- |
| DSH ModuleLoader / Cordis slots | 原产物工厂及 index.apply 使用 ctx.effect、locale、slots | 用宿主入口挂载 App；不伪造已接入 DSH 侧栏和 Plugin Manager |
| DSH Session 导航 | openKnownSession 读取 sessions.list、refresh，再 uiWorkspace.openSession | 接真实原生会话查看能力；没有能力时明确失败，不能传 no-op 后假称已打开 |
| DSH ConfigForm | DeploymentPage/usePageForm 读取 subscribe/getSnapshot，并 mutate(ops,revision) | 机器配置写入缺少原生所有者时用上游自带的只读 fallback；不能让 mutate 恒真 |
| DSH 部署问题分类 | SetupPlace/SetupCode 面向 GitHub、Feishu、deployment，setupText 没有未知 code 的通用 detail fallback | 原生模型/目录权限问题需要准确文案和配置入口；不能伪装成 repositoryUnset 等错误 |
| 双角色默认模型 | 原 ModelField 只显示一个 catalog.default；Reduction 的 orchestrator/worker 有独立凭据和默认项 | 小范围显示适配是必要候选：ModelField 增加角色上下文，两处调用明确传入；不能任选一个默认值代替另一个 |
| 浏览器文档与存储 | Modal、Tooltip、Toast portal 到 document.body；route 是固定 sessionStorage key，draft 用 masterId 分隔 | iframe 有利于保留文档假设；ShadowRoot 不能自动容纳这些 portal。多实例存储需验证，不能改写真实 masterId 来隔离 UI |
| 样式与浏览器能力 | 35 个 DSW token；Clipboard、ResizeObserver、focus/scroll 等标准浏览器能力 | 需要宿主 token、字体、权限和 WebView 检查，不属于 DSH 业务规则 |

模型 role 的含义已经与真实宿主核对：它表示该条目按哪一角色的已存配置评估；localReady 仅表示本机配置完整。跨角色相同 provider/model override 可以成立，但校验只使用目标角色自己的凭据。原 UI 自由输入可保留；公共目录不能被 UI 再过滤成一个推断白名单。缺少 effort 建议不表示禁止输入，最终仍由真实宿主校验。

原控件 CSS 也不能声称无需适配：textarea 使用 0.5px 边框和 10px 圆角，select/input 外壳使用 0.5px、8px，部分焦点圈 offset 为正；Reduction 已确认的是 1px 实线、6px 和 inset 单圈。应保留业务 JSX，用小范围宿主样式适配并实际检查，不能擅自豁免[表单规范](../../skin/form-controls.md)。

现有 CARD iframe 的 sandbox 只有 allow-same-origin，CSP 不允许脚本，它不是 React panel 的可用容器。若使用 iframe，应是独立的可信内置资源入口，不能放宽用户 CARD 的 sandbox。可信同源 iframe 可隔离 DOM/CSS，但不能称为不可信代码安全隔离；宿主权限始终要在原生边界检查。

## 整 panel 与局部复用

| 方案 | 优点 | 实际代价与未验证项 |
| --- | --- | --- |
| 原 App + 新宿主入口 | 导航、确认、轮询、各页和原交互一起保留，最少重写 UI 行为 | 原 25 路 API、Session 导航、setup 语义和原生主题都要真实挂接；当前未完成 |
| 原 SettingsPage + PanelProvider | 可以先核设置/提示词通路，保留原表单和草稿 | 仍需真实 GET state、组导航、配置历史、模型适配；不是丢掉其他 API 就能无改动运行 |
| 原 PromptsPage + PanelProvider | 业务闭包最小，现有提示词服务对应度高 | Provider 仍读取 GET state，PromptsView 要补齐真实 masterId/顶层字段；不等于整个管理页完成 |
| 原 DSH client.js + DSH 兼容壳 | 可保留原构建产物 | 要实现 ModuleLoader、slots、locale、Session 与 ConfigForm 合同；当前没有证明比直接挂载 App 更小，不作为优先路线 |

建议以原 App 为目标，先在隔离验证环境中验证其设置/提示词路径。不能把“先验证部分路径”写成完整 panel 已交付；未实现的原 API 必须明确拒绝，不能用假成功、0 或空列表维持画面。

## 后续实现的最小文件边界

以下只是提案，尚未创建这些实现文件：

1. 固定上游 source、LICENSE、package/lock 与逐文件摘要。保留原业务模块，不复制成四个手写替身。
2. 一个宿主 bootstrap（普通 React createRoot 挂载 App），一个内置 panel HTML 入口。
3. 一个有工作区/授权代次所有权的 transport/父页面挂接，复用已有 native read/control 通道；api.ts 仅增加明确的请求边界接点，保留 ApiError、caller 和 usePoll。
4. 一个宿主 token/控件兼容样式；不修改业务保存规则来适应布局。
5. 明确核准后，settings-kit.tsx 的角色默认显示及 eval.tsx/execution.tsx 两处调用，作为必要平台显示差异。其他业务源码改动须逐项给依据。
6. client-only 构建配置与打包清单接点。现有 assembleWebAssets 是字节收集，不会编译 TSX；构建必须先于 Web 资产组装。
7. 后端补原 API 的真实视图/路由适配，由原所有者负责。已有 RuntimeSettings/RuntimePrompts/Core 的提交规则不再实现一遍。

route.ts/draft.tsx 的存储逻辑优先保留。若确需同源多实例的存储命名空间，应作为单独宿主 Storage 边界核准；不能借此改写 Core masterId，或再建一套草稿业务状态机。当前手写候选不删除，历史证据不覆盖。

## 可验证的构建与接入步骤（尚未执行）

1. 在独立目录核下载回执、commit 与文件摘要，使用原 LICENSE 和锁文件，记录所有必要边界改动。
2. 核对 manifest 指定的 Node/pnpm 版本，执行 `pnpm install --frozen-lockfile`。若依赖不可获取，保留具体失败；本轮没有验证 registry 可用性。
3. 先运行原 typecheck 和显式 panel 测试文件，例如 `pnpm exec vitest run tests/panel-settings.spec.tsx tests/panel-prompts.spec.tsx tests/panel-execution.spec.tsx tests/panel-panel.spec.tsx`。服务端/DSH 测试失败与 client 失败要分别记录，不能省略后宣称全部通过。
4. 新的 client-only 配置沿用原 `?raw` 插件，入口换成宿主 bootstrap，platform 仍为 browser，输出标准浏览器模块；移除 DSH banner/footer 与依赖宿主的 React external 设置，打包本地 React 18.3.1/React DOM/JSX runtime。不要直接运行原 `pnpm build` 后把 ModuleLoader 包装产物当独立资源。
5. 实际构建后检查产物：没有未提供的 __ModuleLoader__、Node 内置模块或 React 裸依赖；保留源映射、输入摘要和许可证。此项只有未来构建与加载后才能判定。
6. 用原 API 合同回放真实 native 读写：完整块、409、no-op、保存后失败、pause、prompt history/preview、pending、最近请求版本；错误状态和原参数完整对应。
7. 在完整应用 iframe/宿主壳验证 390/1440、原 Modal/Tooltip portal、键盘焦点、主题控件、Clipboard、连续切换工作区与撤权；再验真正的 Phone 传输限制。只读静态分析不能替代这些结果。
8. 最后注册已验证的产物并由 Root 统一组装，核源码/产物摘要与既有任务页回归。没有真实 native 能力的项目应明确列为未完成。

本轮 JSON 记录 `built=false`、`installedDependencies=false`、`browserExecuted=false`、`nativeIntegrationVerified=false`。可复用的是已经查清的源码边界；尚未产生编译成功或嵌入成功的回执。
