# SuperAgent 管理 API 的原型移植

管理页读取实际 Thread、Ticket、Decision、来源状态和设置历史。用户停止或重试任务、暂停执行、保存设置时，HTTP 分发调用原有 Engine、Settings 和 Prompts；页面不靠另一份状态副本推断任务进度。

本模块固定对照 deepseek-ai/dsh-superagent-prototype 提交 8c32a9dc5d72c033816c6a8110b37f40cf94fba4 的 app/http.ts、api.ts、views/* 和 settings-history.ts。管理范围是原型的全部 25 路，外层 Desktop/Phone 负责认证、当前 workspace scope 和同源检查。common API 通过宿主控制入口读取或改变真值，不增加 Core 状态。

## 请求处理

~~~mermaid
stateDiagram-v2
  direction LR
  state "已绑定宿主请求" as Received
  state "已匹配路由" as Routed
  state "实际读回已返回" as Read
  state "实际操作已完成" as Written
  state "请求已拒绝" as Rejected
  [*] --> Received
  Received --> Routed: HA01 匹配原型路由
  Received --> Rejected: HA02 未知路由或路径编码错误
  Routed --> Read: HA03 原Store视图读回
  Routed --> Written: HA04 原服务完成操作
  Routed --> Rejected: HA05 参数错误<br/>HA06 原记录缺失或领域拒绝<br/>HA07 设置或提示词版本冲突<br/>HA08 宿主能力失败
  Read --> [*]
  Written --> [*]
  Rejected --> [*]
~~~

请求保留 HTTP method、编码后的相对路径、query 和原始 JSON body；响应保留状态码和原型 JSON 字段。路径参数只在路由匹配后解码。普通 body 最大 128KiB；提示词按机器限制计算上限。宽松分页参数沿用原型默认值，保存版本必须是 JSON 非负整数。

| 方法与路径 | 真值或服务 |
| --- | --- |
| GET state / overview / search | machine、health、Store 和 SourceRegistry |
| GET sources / settings | 原来源实例、设置块及展示声明 |
| POST sources/:id/labels | Settings.refreshLabels |
| GET threads / threads/:key | 原 Thread 与稳定时间线游标 |
| POST threads/:key/unsubscribe | Engine.unsubscribe 与实际上下文投递状态 |
| POST triggers/:id/requeue | Engine.reevaluate 与 requestPass |
| GET decisions / POST decisions/:id/dismiss | 原 Decision 查询与 Engine.dismiss |
| GET tickets / tickets/:id | 原 Ticket、Mandate、Assignment 和 Input |
| POST tickets/:id/retry / tickets/:id/stop | EngineForPeople |
| POST executor/pause | Settings.pause |
| PUT settings/:block | Settings.save |
| GET policy/history / POST policy-sync/:id | 原设置历史与 Settings.sync |
| POST setup/check / GET models | 真实 setup 与模型目录宿主接口 |
| GET prompts / PUT prompts / POST prompts/preview | 原提示词版本、预览和保存服务 |

来源未安装时，仍显示已保存的实例和配置。没有 labels 或 sync 能力时返回原领域错误，不安装替身来源。Source 的表单字段、policy 展示、未命名发送者标签和 deployment facts 由只读展示声明补齐；不存在的宿主能力必须明确失败，不能返回虚构目录、投递确认或 setup 成功。

## 验证边界

视图测试使用真实 Store/SQLite，直接比较原型 fixture 的期望值，并验证过滤、排序、分页、HTML 清理、上下文订阅无授权、Source 缺失和历史配置变化。HTTP 测试检查全部路由、错误状态/code/values、保存冲突及实际持久化结果。接口已声明、静态编译成功或纯视图通过，均不代表 Desktop/Phone 装配已完成。

SuperAgentManagementViewsTest 将固定上游生成的记录装入独立 JDBC SQLite，逐项比较完整 JSON。对象属性顺序不影响比较；数组顺序、缺失字段与显式 null 均参与比较。settings 原始 JSON 的属性顺序单独保留，因为原型的 policyVersion 对它求摘要。期望文件、原源码摘要和生成脚本分别在模块的 test/resources/superagent/management-reference.json、dev/checks/plugin/harness/superagent/management-reference-lock.json 和 management-reference.mjs；生成脚本直接执行原型视图与 Store，不调用 Kotlin 实现。

SuperAgentManagementApiTest 通过真正的 WorkspaceRuntime、Engine、Settings、RuntimeServices 和 SQLite 调用全部 25 路。重试后读回 Assignment 数量，停止后读回 human 结束事实，保存后读回设置和提示词版本，并核对未投递的提示词通知仍是 pending。来源名称读取与名单同步使用显式外部端口，保存和版本检查由原服务完成。模型目录用例验证异步等待不占用控制线程、返回前撤权拒绝；它没有执行模型推理。

HA02 的证据是未知路由或错误编码得到 404/400；HA03/HA04 同时检查响应与原存储；HA05 保留参数位置和 body 上限；HA06 保留原领域 code/values；HA07 核验 409 后原版本未改变；HA08 保留真实宿主异常。比较器的负例包括把冲突改为成功、删除一路请求、伪造重试但不增加 Assignment，以及倒置时间线。

桌面保存设置后可能重启工作区。已进入面板的请求先完成，计划重启再让原 Runtime 开始退出。到达下一实例的请求等待原实例释放同一状态目录。HA07 的桌面回归在保存回执要求重启后立即重交旧版本，检查实际 409，再重开并读回每次成功保存后的版本与内容。每次控制操作和返回仍在原有的短授权门内检查，权限变化可立即拒绝请求。

在仓库根目录运行模块测试，设置系统属性 superagent.management.evidence 可导出每项视图和 API 回执。再执行：

~~~sh
node dev/checks/plugin/harness/superagent/verify-management-api.mjs <回执目录> <报告.json>
~~~

核验器检查固定期望的摘要、完整视图、全部路由、持久化观察值和 HA01—HA08 覆盖。它需与成功的 JUnit 测试一起作为门禁。TypeScript loader 仅用于测试目录里的原型对照，生产运行不需要 Node 或 TypeScript。

外层平台仍须独立验证同源、配对、工作区授权及返回前复核。通用 Kotlin 参数解析器目前不携带 Zod 的完整嵌套 issue 元数据；API 自身的参数校验保留字段路径，深入设置块的解析错误不能宣称与 Zod 消息逐字相同。真实模型、账号、命令环境、原生 Shell 和原会话交付也不由这组公共 API 测试代替。
