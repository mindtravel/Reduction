# 手机控制请求的丢回执与重试

电脑可能已经执行手机请求，但手机没有收到启动回执。手机在本次调用内继续使用原业务请求 ID，每次传输重新生成加密信封。电脑根据同一个业务 ID 返回已有执行状态。电脑重启后，如果磁盘已有请求登记，就保留原登记并拒绝再次执行。

## 重试分类与时间预算

中转返回 502、503、504，或连接中途断开，表示电脑隧道正在重连，请求没有得到回答，手机按网络失败重试。401、403、409、426 是配对或版本拒绝，不重试。电脑已经回答但给出错误时，也不重试。

模型请求的启动、读取和关闭各自按时间预算退避：0.5、1、2、4、8 秒，总预算约 20 秒，长于电脑隧道 1–5 秒的重连退避。每次重试沿用原业务请求 ID；读取沿用原偏移。预算用完才报告电脑不可用，中间的失败不改变顶栏连接状态。传输已经耗尽预算时，关闭只尝试一次，电脑会让空闲的执行自行过期。

加密信封 ID 和 nonce 用于验证单次传输，业务请求 ID 用于识别同一次执行。拒绝旧信封重放和防止重复业务执行分别由密封交换与桌面请求登记承担。

## 回执恢复状态机

~~~mermaid
%%{init: {"layout": "elk"}}%%
stateDiagram-v2
    direction LR
    state "等待请求" as Ready
    state "电脑已接受执行" as Accepted
    state "手机未收到回执" as Unknown
    state "桌面进程已重启" as Restarted
    state "原请求重新送达" as Retried
    state "读回原结果" as Returned
    state "拒绝重复执行" as Refused
    state "保留未确认的原请求" as Retained
    [*] --> Ready
    Ready --> Accepted: PR01 真实端点接受启动
    Accepted --> Unknown: PR02 副作用提交后丢失启动回执
    Unknown --> Retried: PR03 同进程按原业务身份重试
    Unknown --> Restarted: PR04 桌面进程退出后重新打开原数据
    Restarted --> Retried: PR05 新进程收到原业务身份
    Retried --> Returned: PR06 现存执行返回原结果
    Retried --> Refused: PR07 磁盘登记阻止重新执行
    Retried --> Retained: PR08 重试耗尽后停止外层重执行
    Returned --> [*]
    Refused --> [*]
    Retained --> [*]
~~~

| 边 | 实际证据 |
| --- | --- |
| PR01 | PhoneWorkspaceControl 经真实 SealedPersonalExchange 到 PhoneAssistantEndpoint，端点接入 PhoneDotStreams 和 PhoneModelRequestClaims。 |
| PR02 | 副作用向独立 SQLite 表新增一行并提交后，传输夹具丢弃启动回执。该表没有按请求 ID 去重的约束。 |
| PR03、PR05 | 记录两次密封请求的 nonce、业务 ID、请求内容摘要和进程 ID。业务 ID 与摘要相同，nonce 不同。 |
| PR04 | 第一个桌面子进程实际退出，第二个进程以不同 PID 打开相同配对库、授权文件和请求登记目录。 |
| PR06 | 手机收到原结果。独立数据库连接读取副作用表，行数为一。 |
| PR07 | 已完成和执行结果未知分别测试。新进程拒绝旧业务请求，副作用仍只有一行，原 claim 文件保留。未知场景没有结束回执。 |
| PR08 | 经过真实 ChatSession、ModelLoop 和 PairedApiModel，原请求的启动回执持续丢失至内层重试耗尽。外层不会把未知完成当成可以新建执行的网络失败，磁盘仍只有一个业务 ID 和一行副作用。 |

## 测试入口

PhoneControlRetryIntegrationTest 运行真实手机请求实现。独立桌面 JVM 使用真实配对、加密交换、桌面端点、执行流和持久化请求登记。测试只替换 SSH 字节传输与上游操作，上游操作每次调用都会新增一行，重复执行会留下第二行。

四个场景分别丢弃同进程启动回执、在完成回执保存后终止桌面进程、在副作用提交后且结束回执保存前终止进程，以及让完整会话处理耗尽的未知回执。手机自身的重试逻辑决定下一次发送，测试不另写重试或去重逻辑。

未知完成以 PhoneModelExecutionUncertain 返回，transportRequestId 保留原业务身份，cause 保留传输失败。完整会话测试核对外层重试次数为零，并从异常字段核对原身份。诊断记录执行结果未知及禁止自动新建执行，用户提示保持简短。

PhonePairedModelRetryTest 在同一进程里使用真实桌面端点：短于预算的中转中断以同一 ID 恢复且不报告断线；超过预算时只报告一次断线并返回未确认；配对拒绝不重试。PhoneRelayStatusTest 核对中转状态码的分类。

运行 Gradle 的 :platform:android:testDebugUnitTest --tests '*PhoneControlRetryIntegrationTest'。测试输出 reports/phone-control-retry/<测试任务>/observed.json，由 dev/checks/integration/phone-control-retry.mjs 读取实际观测并验证 PR01–PR08。负对照包括第二次副作用、变化的业务 ID、重复 nonce 和缺少重启观测。phoneControlRetryDoubleEffect=true 会让上游操作真实提交两行，验证单次副作用断言能够失败。

本契约覆盖同一次完整会话的自动重试，以及桌面重启后的重放拒绝。跨手机进程恢复需要持久保存调用身份及可查询的执行结果，不能由本次内存中的请求 ID 推导完成。
