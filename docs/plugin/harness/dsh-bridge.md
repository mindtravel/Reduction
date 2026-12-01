# DSH Harness 接入契约

当用户选用 DSH 时，Assistant 将已经保存的原消息交给指定工作区的 DSH。用户随后从同一个对话查看进度、回答待答事项并打开原报告。Kotlin 侧提供 `TaskHarness` 适配，DSH 侧持有工作区状态，并用 Source、Dispatcher 和 Session 执行任务。

## 固定上游的接入点

| 上游代码 | 本次接入用途 |
|---|---|
| `src/index.ts` 与 `src/app/runtime.ts` | `dsh-superagent` 通过 Cordis 装配 Runtime。每个工作区使用独立的 Runtime 状态目录，由 DSH 统一关闭。 |
| `src/sources/host.ts`、`src/sources/kind.ts`、`src/sources/github.ts` | 已有 `orchestrator` Source 注入、`SourceContext.receive` 和回传 Channel。Reduction Source 按此机制录入原消息和回送结果。 |
| `src/app/http.ts` | `/orchestrator/api` 提供同源管理面板使用的查询与控制。Reduction Source 的原消息身份、设备授权和持久交付确认需要独立的认证 RPC 合同。 |
| `src/deployment.ts` | 固定版本的 stateDir 配置要求 POSIX 形态，启动检查依赖配置好的 GitHub CLI、账号和仓库。原生 Windows 与纯 Assistant 工作区分别验证这些依赖，缺失条件通过运行状态说明。 |

上游依据为固定提交下的 [Source 端口](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/sources/host.ts)、[管理路由](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/http.ts)和[部署检查](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/deployment.ts)。

## 进程、认证与消息

- 宿主按工作区身份和授权代次绑定 DSH。向受管子进程通过继承的控制管道交付启动参数和本次连接凭据，等待就绪回执。使用只监听本机的认证 RPC；普通网页和其它工作区缺少凭据。RPC 在就绪时核对协议版本和预期实例身份。重启重新建立连接，工作区持久身份与已提交请求保留。
- 提交携带已保存的消息 ID、原对话身份、工作区、授权代次、内容摘要和允许读取的原件引用。宿主在提交时核验原消息与授权。DSH Source 用稳定身份调用上游 `receive`。只有持久接收后才返回确认。重试携带原身份和摘要，重复提交返回原接收结果。
- 状态和控制只经 RPC。对 Ticket、Attention 与 Result 读取校验作用域，分页结果关联同一版本。停止、重试、回复及确认复用宿主授权检查和上游状态变化。正式的对话保存回执交回 DSH 后，才确认本次结果已送达。
- 宿主切换 Harness 时等待原实例确认退出。进程拥有 Node、运行时和 MCP 的生命周期。工作区解绑、授权撤销、超时和进程异常均产生可诊断回执。Kotlin 侧只使用协议消息，状态库和浏览器生命周期由各自持有者管理。

## 可执行回归的状态边

### 连接与回收

```mermaid
stateDiagram-v2
    [*] --> Closed
    Closed --> Starting: DH01 启动受管进程
    Starting --> Ready: DH02 核对实例和版本后就绪
    Starting --> Closed: DH03 拒绝未认证或版本不符的实例
    Ready --> Ready: DH04 拒绝不匹配的工作区授权
    Ready --> Closing: DH05 停止或切换
    Closing --> Closed: DH06 确认整个受管进程退出
    Closing --> Closing: DH07 回收未确认时保留所有权
    Ready --> Closed: DH08 进程退出，等待重开
```

### 提交与交付

```mermaid
stateDiagram-v2
    [*] --> Saved
    Saved --> Accepted: DD01 原消息进入 Source 并持久确认
    Accepted --> Accepted: DD02 重复提交读回相同接收结果
    Accepted --> Available: DD03 上游生成交付记录
    Available --> Available: DD04 未获对话保存回执，保留待送
    Available --> Confirmed: DD05 核对原对话保存回执后确认
    Confirmed --> Confirmed: DD06 重开读回同一交付
```

| 状态边 | 使用真实入口取得的证据 |
|---|---|
| DH01–DH04 | 记录受管进程退出与就绪信息。认证错误、握手版本错误、只读范围越权或旧授权请求被拒绝，目标 Runtime 保持原状态。 |
| DH05–DH08 | 观察实际退出、拒绝替换未回收的实例、重启后的新连接和原工单读回。 |
| DD01–DD03 | 从桌面 Assistant 提交消息并核对 Source 回执。重放相同请求后只有一条 Trigger。独立读取 Ticket 和报告交付记录。 |
| DD04–DD06 | 丢弃一次响应、重开进程并补送。用宿主对话存储读取完整报告、摘要与回执，核对重复确认和错误作用域。 |

首个实现批次接通进程握手、生命周期及原消息与交付回路。Browser MCP 在独立阶段接入 DSH Worker。固定版本是否支持纯 Assistant 工作区和各平台原生启动，须由相应宿主集成试验确认。 [实现待办](../../dev/TODOLIST.md#2-dsh--playwright)
