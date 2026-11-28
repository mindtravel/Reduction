# Android SSH 传输

手机已经登录 SSH，公网转发仍可能不可达。传输层保留命令退出码、标准输出和标准错误，业务层据此判断服务状态。用户取消等待、握手或读取时，该请求应及时结束并释放自己的资源，同连接中的其他请求仍可完成。

## 请求状态机

```mermaid
%%{init: {"layout": "elk", "state": {"rankSpacing": 140, "nodeSpacing": 140}}}%%
stateDiagram-v2
    direction LR
    state "等待执行" as Waiting
    state "建立并核验连接" as Connecting
    state "命令执行中" as Running
    state "成功返回" as Succeeded
    state "命令失败" as CommandFailed
    state "执行结果未知" as Unknown
    state "已取消" as Cancelled
    state "连接代次已失效" as Invalidated
    state "连接失败" as ConnectFailed
    [*] --> Waiting
    Waiting --> Connecting: ST01 开始新连接
    Connecting --> Running: ST02 核验连接后打开命令
    Waiting --> Running: ST03 复用当前连接
    Running --> Succeeded: ST04 取得零退出码和完整输出
    Running --> CommandFailed: ST05 取得非零退出码
    Running --> Unknown: ST06 未取得可确认的退出状态
    Waiting --> Cancelled: ST07 等待期间取消<br/>ST12 请求开始前已取消
    Connecting --> Cancelled: ST08 握手期间取消
    Running --> Cancelled: ST09 读取期间取消
    Running --> Invalidated: ST10 执行期间连接被关闭或替换
    Connecting --> ConnectFailed: ST11 连接或核验失败
    Connecting --> Invalidated: ST13 连接结果迟到且代次已失效
    Succeeded --> [*]
    CommandFailed --> [*]
    Unknown --> [*]
    Cancelled --> [*]
    Invalidated --> [*]
    ConnectFailed --> [*]
```

| 边 | 独立证据 |
| --- | --- |
| ST01–ST03 | 会话工厂调用次数、会话身份和 channel 身份。复用连接只增加 channel。 |
| ST04–ST05 | 分别核对退出码、stdout、stderr。非零退出即使正文是合法 JSON，正文接口仍抛出含原结果的异常。 |
| ST06 | 读取中断或 channel 关闭却缺退出状态时返回结果未知，并保留失败阶段。 |
| ST07 | 一个请求正在建立连接时取消等待者。等待者及时结束，未创建会话或 channel。 |
| ST08 | 握手取消后候选会话收到 disconnect，未成为可复用连接。 |
| ST09 | 被取消的 channel 关闭，调用方收到取消异常，同会话另一请求正常完成。 |
| ST10 | close 或替换使旧请求停止。旧请求的迟到失败不能关闭新连接，旧结果不能成功返回。 |
| ST11 | 连接或核验失败可追溯，候选会话未成为可复用连接。 |
| ST12 | 已取消信号在第一次网络动作前被拒绝，工厂和 channel 计数均为零。 |
| ST13 | close 不等待网络握手。迟到的候选被断开，失效代次无法重新变为已连接。 |

## 并发与接口

`PcGateway.executePinned` 返回 `PcCommandResult`。现有正文接口只接受退出码零。非零退出抛出 `PcCommandFailed`，其中保留原结果。`PcTransportException` 表示未取得完整执行结果，包含失败阶段和命令是否可能开始。取消使用 `CancellationException`。

连接建立的等待支持取消。连接状态锁只保护会话、配置与代次的检查和切换。每个命令独立持有 channel，网络读取期间不占用连接状态锁。close 或连接替换使旧代次失效，发布新会话和返回命令结果前都重新检查。一个命令失败不会关闭同一健康会话上的其他命令。

主机指纹由 `HostPins` 和 `verifySshSession` 核验。连接同时绑定建立时的可信指纹，指纹变化后重新握手，旧连接的结果失效。握手取消会断开候选，保存新指纹前检查取消。

## 回归验证

`SshPcClientTest` 通过生产客户端入口运行，以可控 JSch session/channel 替换网络边界。锁闩、输入流、退出状态、工厂计数和 disconnect 回执提供独立观测。JUnit 生成的记录由 `dev/checks/platform/android/ssh-transport.mjs` 接入通用状态机验证器，核对 ST01–ST13 顺序与覆盖。删除取消回执的负对照必须失败。测试数据全部置于临时目录。

