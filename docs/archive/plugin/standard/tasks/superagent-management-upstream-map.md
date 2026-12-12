# 工作区管理与固定上游的对应

以 DeepSeek SuperAgent `8c32a9dc5d72c033816c6a8110b37f40cf94fba4` 的实际 panel 调用链为准。这里比较的是当前冻结 UI 草稿，不宣称已经等价完成。后台仍按原服务保存整个设置块，不能为了现有界面增加隐藏字段补回、隐式合并或另一套保存规则。

后台调用链对应见[管理入口逐项复核](../../harness/agent-company/superagent-management-upstream-review.md)。两端共同以原服务为所有者，界面和 transport 都不另造保存语义。

本地上游是源码归档，没有 `.git`；其 `src/core/index.ts` 摘要与仓库 reference-lock 一致。审阅的 panel 文件另行记录 SHA-256，不能用归档目录名代替版本证据。下列行号对应这次冻结文件。

## 块、模型与执行设置

| 上游源码与实际行为 | 当前 UI 对应 | 判断 |
| --- | --- | --- |
| [settings.tsx:13](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/settings.tsx#L13) 将来源、评估、执行、提示词、部署分组；评估包含 Policy 和 Eval 两个块。 | [管理模块](../../../../../plugin/standard/tasks/ui/workspace/superagent-management.js):4、142，按运行、评估、规则、来源、执行、提示词导航。 | 分组拆开是展示适配，不改变块身份。部署仍属于现有本机配置；本页尚无部署功能，不能宣称完整 panel 已移植。 |
| [views/settings.ts:23](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/views/settings.ts#L23) 返回完整 `blocks.policy/eval/executor` 的 value、revision，以及来源元数据和环境声明。 | 管理模块:48 `receiveSettings` 保留返回的完整块值；:99 保存整块。 | 保持整块语义。若 adapter 把未安装来源的策略从 policy.value 裁掉，UI 无法补回；须在结构复核中修正 adapter 投影，不能在保存服务里偷偷合并。 |
| [settings-kit.tsx:33](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/settings-kit.tsx#L33)、[http.ts:196](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/http.ts#L196) 发送 `{value,revision}`，后端固定 panel 来源。 | 管理模块:94–108，发送 settings_save 的 block/value/revision，不发送 origin。 | transport 名称是平台封装；原服务的 revision 检查、整块校验和效果不能改变。 |
| [execution.tsx:80](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/execution.tsx#L80) 把 maxWorkers 与 blockedCommands 的原始输入留在草稿，只在提交时转数字、按空格或逗号分隔命令。 | 管理模块:9–12 的 rawBlock/wireBlock；执行表单:155。 | 保持。数字空字符串送 null，目录为空沿用宿主默认；没有在输入过程中改写命令分隔符。 |
| [eval.tsx:195](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/eval.tsx#L195) 显示 off/observe/auto、超时、模型，timeout 原始文本在保存时转数字。 | 管理模块:149 的评估表单及 wireBlock。 | 保持字段与取值，不把主动模式当成明确请求的授权开关。 |
| [settings-kit.tsx:72](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/settings-kit.tsx#L72) 模型字段是可输入的 provider/model/effort，并用真实 GET models 的 datalist 提示；空值继承默认。 | [字段模块](../../../../../plugin/standard/tasks/ui/workspace/superagent-management-fields.js):25；输入框仍可输入，提示来自 adapter 的真实目录，但按额外 role 元数据过滤 models。 | 按角色显示本机默认项是平台适配；**额外过滤目录没有上游 ModelField 依据**，可能隐藏宿主合法条目，应移除或由原公共目录合同明确决定。不能添加第二套模型可用性规则。不得补静态模型或 effort，不将 localReady 称为远端可连接。 |
| [execution.tsx:54](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/execution.tsx#L54) 环境变量来自宿主声明，点击向 prepare 插入带引号的变量引用。 | 管理模块执行表单的 environment.variables 列表。 | 保持。工单专属变量只显示声明，不编造当前值；打开表单不执行 prepare。 |
| [eval.tsx:42](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/eval.tsx#L42) 规则可编辑名称、说明、启用状态，复制或添加使用新稳定 ID。 | 管理模块:199 `renderPolicy`。 | 保持该数据操作；仅使用字面 DOM 文本呈现规则内容。 |
| [eval.tsx:142](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/eval.tsx#L142) 仅对 `installed && source.policy` 的来源显示专有策略字段、接收范围表和同步能力。 | 管理模块:216–225 对缺少 policy 元数据的已安装来源，另造了“允许的发送者”字段。 | **无上游依据的新增行为。应撤回 fallback，严格按实际 Source policy 元数据显示能力。不能要求 adapter 伪造能力来配合表单。** |
| [settings-kit.tsx:240](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/settings-kit.tsx#L240) SourceField 按声明呈现 switch/select/number/text/fact/rows，包含 labels、只读事实、选择与标签刷新。 | 字段模块:52 `schemaFields`；来源模块:187。 | 常见字段已有对应；rows 的 choose/refresh 与配置历史未实现。当前只安装 Assistant 且无额外字段，不能因此宣称外部 Source 表单完整支持。 |
| [settings-kit.tsx:123](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/settings-kit.tsx#L123) ConfigHistory 读取真实块保存历史和变更。 | 当前只显示块 revision；提示词历史另有实现。 | **能力缺口**，不能把一个版本号当作配置历史。 |

## 草稿、冲突、暂停与重启

| 上游源码与实际行为 | 当前 UI 对应 | 判断 |
| --- | --- | --- |
| [draft.tsx:21](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/draft.tsx#L21) 三路合并，记录按 id/chatId 对齐，删除与修改冲突保留本地输入并列路径。 | [草稿模块](../../../../../plugin/standard/tasks/ui/workspace/superagent-management-draft.js):7 `merge3`。 | 算法保持；对象构造用 Object.fromEntries 保留字面 `__proto__` 键而不修改原型，是实现安全适配。 |
| [draft.tsx:136](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/draft.tsx#L136) sessionStorage 保存 base/value/revision，基于 masterId 与块分隔草稿。 | 管理模块:25 按 workspaceId、外部 workspaceBinding 与块分隔；离开后迟到回复被实例 generation 拒绝。 | 多工作区与授权代次隔离是平台适配；不自行推导内部 Core 目录身份。 |
| [draft.tsx:160](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/draft.tsx#L160) 409 后 reload，再三路合并；冲突是 notice，phase 仍为 editing。[SaveBar:198](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/draft.tsx#L198) 只按 dirty/busy 禁用保存。 | 草稿模块:39、55、60；管理模块:81–91 引入独立 Conflict phase，必须点“保留我的修改”才可保存。 | **无上游依据的额外确认步骤。应恢复 notice + editing 的流程，不让后台增加另一种冲突解决操作。** |
| [draft.tsx:92](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/draft.tsx#L92) 保存成功先 awaitingRevision，直到读取 revision 不小于保存回执才 clean。 | 管理模块:103、107 把 readback.revision 与回执 revision 要求为严格相等，且没有独立 awaitingRevision。 | 同一返回中携带真实读回可以减少轮询，但**严格相等不是上游条件**，会拒绝合法的较新读回。应按 `>=` 与原等待语义对齐，不能倒过来限制服务并发。 |
| [draft.tsx:150](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/draft.tsx#L150) 保存失败保留 draft，不把失败当作保存或生效完成。 | 管理模块:112–123 保留输入；operationMayHaveCommitted 时单独说明部分提交可能已发生。 | 后提交失败诊断是平台回执补充，不改变原服务的提交顺序，也不能用 readback 伪装后续应用已完成。 |
| [execution.tsx:22](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/execution.tsx#L22) pause 为独立操作，不传 executor 块 revision；[同文件:35](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/execution.tsx#L35) 通过 ConfirmButton 确认后提交并 reload。 | 管理模块:176 的 pause 独立调用与读回保持；当前按钮一次点击直接提交。 | 独立块保持；**省略上游确认是交互语义差异**，不是平台必需变化，应对齐上游而非另外修改 pause 服务。 |
| [draft.tsx:167](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/draft.tsx#L167)、[provider.tsx:85](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/provider.tsx#L85) restarting 时进入重启观察，轮询状态，恢复后让依赖页面重新读取；普通 settings 也 usePoll。 | 管理模块保存后仅显示“等待运行时重启”；[导航模块](../../../../../plugin/standard/tasks/ui/workspace/workspace-chief.js):653 暂停旧任务页轮询，管理自身目前只手动 refresh。 | **行为缺口。** 文案不假报已重启，但缺恢复观察与自动刷新。原生宿主重启对象不同，需要先核准可观察事实，再按相同等待/恢复含义接入，不能只加一个成功提示。 |

## 提示词与实际版本

| 上游源码与实际行为 | 当前 UI 对应 | 判断 |
| --- | --- | --- |
| [prompts.tsx:29](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/prompts.tsx#L29) 统一 config 草稿，以 baseRevision 保存；团队段落、内置覆盖与技能属于同一版本。 | 管理模块:236 `renderPrompts` 与 :99 prompts_save。 | 保持整份 config + baseRevision，不把段落编辑变成独立业务保存。 |
| [prompt-config.ts:30](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/prompt-config.ts#L30) 覆盖保留原 base；新覆盖取当前 base；与默认文字相同就删除覆盖。 | 管理模块提示词 editor 的 overrides 更新与恢复默认。 | 数据操作保持；恢复只改草稿，没有直接切换正在使用的提示词。 |
| [prompts.tsx:161](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/prompts.tsx#L161) 默认文本更新时展示实际差异，可保留自己的文本并更新 base，或采用新默认。 | 当前只有更新提示及两个操作，没有展示 previous/current 的真实差异。 | **展示能力缺口。** 不应把缺少比较内容的按钮称为已经完成默认版本核对。 |
| [prompts.tsx:191](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/prompts.tsx#L191) 进入完整预览及 config 变化时自动请求；回复与那份 config 配对，旧回复被忽略。 | 管理模块:272 `renderPreview` 通过额外“生成预览”按钮手动请求；config/序号隔离已有实现。 | 旧回复隔离保持；**手动生成是新增操作步骤**，没有上游依据，应回到原自动请求条件。 |
| [prompts.tsx:180](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/prompts.tsx#L180) 完整预览按主/worker/skill 展示，支持与已保存或默认文本比较、折叠相同行、编辑来源跳转、复制全文。 | 当前展示主/worker/skill 的原样全文；没有分段比较、来源跳转与复制操作。 | **能力缺口**，不算完整预览面板等价。不能仅凭收到了 preview 字符串宣布移植完成。 |
| [prompts.tsx:257](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/prompts.tsx#L257)、[prompt-config.ts:22](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/prompt-config.ts#L22) 历史版本载入草稿，移除当前已不存在的内置覆盖；还要再次保存才形成新版本。 | 管理模块:289 `renderHistory` 读取 selected，载入 config 并过滤不存在 parts；不调用保存。 | 保持。没有新增“激活历史版本”操作，也不覆盖当前会话绑定版本。 |
| [http.ts:208](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/http.ts#L208) 保留保存 revision、next-request 与 context_delivery 的事实。 | 管理模块:228 `promptStatus` 另显示宿主真实 session/revision/running 和 notificationPending；保存文案不称正在执行的请求已切换。 | 实际绑定状态是本机运行时的事实投影；必须来自真实 ModelInput/Session 记录，不能由“保存成功”推导。当前等待原生快照验收。 |

## 继续实施前的界限

先撤回上表没有上游依据的额外操作，再处理缺失的原有能力。平台差异只解决多工作区、授权代次、原生通信、实际读回和皮肤展示；不改 RuntimeSettings/RuntimePrompts 的块、版本和保存含义。

现有浏览器夹具是开发边界，不能证明 adapter stub 可用。正式验收需要固定上游行为路径、真实 adapter 请求/响应与应用 DOM 三方对应，并保留第一条偏离边的证据。当前生产文件冻结，尚未开始宣称管理页全绿。

[固定上游草稿差分](../../../../../dev/checks/plugin/standard/ui/superagent-management-reference.mjs)直接选取并转译归档中 draft.tsx 的原始纯函数，调用真实 draftReducer/merge3；没有重写一份期望 reducer。首轮四条路径中，不相交合并、保存失败保稿、按身份合并列表一致；同字段冲突出现差异：上游可再次提交，当前 UI 必须额外确认。差分返回非零并保存双方观察。现有本地草稿单测曾把这项额外步骤写成预期，即使通过也不是等价证据，后续须按上游修正这些断言。

```shell
node dev/checks/plugin/standard/ui/superagent-management-reference.mjs --upstream D:/Reduction-review/superagent-upstream-8c32a9d --evidence D:/Reduction-review/superagent-management-ui-20261201/upstream-draft-red-1
```

证据目录必须是新目录，以保留已有红灯。该差分只核对纯草稿行为，不代替真实浏览器、原生保存或权限测试。
