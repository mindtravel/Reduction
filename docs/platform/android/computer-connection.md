# 手机电脑连接状态

手机打开后先检查当前选择的电脑。顶栏显示“检查中”，只有通过当前电脑的配对业务通路收到有效回执才显示“已验证”和验证时间。SSH 登录成功、个人库曾经同步完成均不能单独产生可用状态。电脑停止服务或网络中断后，当前检查失败会立即撤销确认；没有新回执时，旧回执到期也会撤销。

SSH 连接、个人库配对、Assistant 授权、同步进度分别由各自所有者报告。个人库同步进度仍以本机提交为准。“已验证”表示最近一次同路径检查有效，实际请求仍在电脑提交点复核授权并处理失败。

通过 SSH 连接已安装的 Windows 桌面时，手机使用固定的回环入口。桌面使用自选端口时，同一个桌面进程仍在固定入口接收配对、同步和工作区请求。PC02 以原有个人库健康回执和密封权限目录为证据。固定入口被占用、停止或返回其他库时沿 PC04 或 PC06 报告连接检查失败。桌面入口回归在两个独立端口上检验同一库的回执及非配对路由拒绝。

## 连接就绪状态机

~~~mermaid
%%{init: {"layout": "elk", "state": {"rankSpacing": 140, "nodeSpacing": 140}}}%%
stateDiagram-v2
    direction LR
    state "停止" as Stopped
    state "未连接" as Disconnected
    state "检查中" as Checking
    state "电脑可用" as Ready
    state "等待配对或授权" as Required
    state "服务不可用" as Unavailable
    [*] --> Disconnected
    Disconnected --> Checking: PC01 用户连接或前台检查
    Checking --> Ready: PC02 当前代次认证握手成功
    Checking --> Required: PC03 配对或授权缺失
    Checking --> Unavailable: PC04 超时或传输协议失败
    Ready --> Checking: PC05 有效期届满或重新检查<br/>PC07 目标或授权身份变化
    Ready --> Unavailable: PC06 当前通路请求失败
    Required --> Checking: PC08 配对授权后重新检查
    Unavailable --> Checking: PC09 有界退避后重试
    Checking --> Checking: PC10 丢弃旧代次回执<br/>PC17 检查期间更换目标或授权身份
    Ready --> Stopped: PC11 用户停止
    Checking --> Stopped: PC12 检查期间停止
    Required --> Stopped: PC13 等待期间停止
    Unavailable --> Stopped: PC14 故障期间停止
    Disconnected --> Stopped: PC15 未连接时停止
    Stopped --> Checking: PC16 用户重新连接
    Ready --> Ready: PC18 可用期间丢弃旧代次回执
    Stopped --> Stopped: PC19 停止后丢弃迟到回执
~~~

检查身份包含所选通路、目标、已配对主机和连接代次。断开、配置变更和通路切换取消旧检查。旧检查成功、失败及超时回调只允许结束自己的检查，不能写入新检查状态。每次检查有独立取消信号和截止时间，后台调度不会把正在等待的取消放进普通请求队列。

检查使用同一个配对电脑入口读取健康和密封 catalog；直连时受已核对主机身份约束，转接时受配对密钥算出的凭证约束。未配对时返回等待配对。已配对时验证回执的协议与配对身份，catalog 未授权时返回等待授权。UI 只投影控制器状态，不能由 SSH 布尔值、登录状态或同步进度推断 Ready。

请求失败和有效期失效均以单调时钟判断。生产计时使用包含设备休眠的 elapsedRealtime，休眠不会冻结旧回执的有效期。失败只影响它所属的连接身份；已停止状态不会自动重连。前台恢复立即重新检查，页面不会沿用上一前台会话的可用状态。

每次状态观察只读取一份当前设置和一次时钟；目标、主机指纹和连接代次变化会弃用旧回执。后台监测沿用配置变更通知和身份核对，稳定时每 500ms 只复核连接与有效期。连接页的定时核对只重读连接状态，用于有效期到达和丢失连接事件后的兜底；个人库进度事件只重读个人库状态，不重查连接。状态和进度没有变化时不重写页面。打开连接面板安排的补查在关闭面板时取消。

Stop 保留配对身份，同时撤销本会话代次并取消自有的在途请求。切换直连或转接、更换电脑同样退休原会话。显式 connect 才能创建新会话。请求同时受调用方和会话取消约束，返回前复核配对与代次，完成后解除两份订阅。旧 connect 的取消只能回滚自己发布的会话。业务 Ready 仍由当前代次的密封握手产生。

当前 Android 界面没有导出的停止连接 bridge 调用。关闭电脑面板只改变显示并取消面板补查，不调用 PcController.close。这里的停止边和相应用例证明控制器接口行为，不能作为 UI 停止按钮的验收。

## 测试与证据

配对与后台个人库交换共用一把串行锁。配对排队每 50ms 检查自己的取消信号和用户操作序号，取消排队不会停止正在进行的健康交换。PhoneSyncQueueCancellationTest 读取实际 SQLite 提交和传输计数，核对取消后没有额外 health/join，正常排队仍按顺序执行。

配对和切换连接在开始时记录用户操作序号。停止或新的连接操作会使旧操作失效，并取消其网络请求。旧操作完成回调不能重新启用已停止的连接；失败的操作重新检查实际保留的目标，不恢复过期的可用回执。

Gradle 为每个测试任务设置独立的回执位置，例如 platform/android/build/reports/computer-connection/testReleaseUnitTest/observed.json。根 :verifyRelease 包含 :platform:android:verifyConnectionContracts，在 release 单测后自动核验 PC、SSH 和 PhoneControlRetry 三组实际状态回执。更新与手动检查反馈由独立的 :platform:android:verifyUpdateContracts 验证，也属于根门禁。

PcControllerReadinessTest 从实际控制器读取状态，并捕获 EventSink 的界面事件。测试先复现 SSH 已连接但 relay 失败仍报告 connected 的 PC04 偏离，再覆盖过期、旧代次、停止、恢复、转接通路和并发检查。取消测试核对取消信号与实际等待结束。PhoneCodexRouteTest 使用真实密封交换和隔离个人库验证业务握手、撤权、错误回执以及同请求身份恢复。

浏览器通过真实前端模块显示控制器回执，核对顶栏、详细状态和同步进度。状态图适配器从测试产生的回执读取观测值，交给通用状态机套件验证边覆盖，并保留篡改观测值的负对照。真机使用独立调试包和隔离电脑资料，检查服务中止、恢复、前后台切换与实际作答。

`PcControllerReadinessTest` 保留连接失败、过期、转接通路、停止、配置切换和超时的原有用例，另生成完整状态轨迹。每条轨迹同时记录 `statusJson()`、`isConnected()`、实际 `EventSink` 事件增量、检查次数和取消信号状态。PC10、PC18、PC19 还核对迟到检查的真实结束、旧代次和未新增界面事件，避免用测试设定的目标状态代替控制器回执。报告保存被测控制器、依赖、测试和本文的 SHA-256。`PcNativeAuditTest` 以真实设置存储和计数器核对 60 秒与 10 分钟稳定前台的设置读取、事务与传输状态检查次数，并验证断开探测和有效期续约。连接页浏览器回归记录相同前台时长下的桥接读取与 DOM 写入。

Android 定向入口为 `:platform:android:testDebugUnitTest --tests '*PcControllerReadinessTest'`。该 Gradle 命令写入 `platform/android/build/reports/computer-connection/testDebugUnitTest/observed.json`。直接运行 JUnit 时，可通过 JVM 属性 `reduction.pcConnectionEvidence` 指定回执位置。随后运行 `node dev/checks/platform/android/computer-connection-contract.mjs --trace <回执文件>`，核对 PC01–PC19 全覆盖。适配器会故意把已观察的 Ready 改成 Unavailable，并删除 PC18，确认这两类负对照均失败。

SSH 命令结果与取消规则见 [SSH 传输](ssh-transport.md)。连接和同步共用 [工程行为约定](../../overview/engineering-contracts.md)。

## 连接页刷新状态

个人库同步进度连续变化时，顶栏的连接标记和详细连接状态不跟着重查。只有回到前台、收到连接变化或回执到期时核对一次连接；显示值没有变化就不重写页面。

```mermaid
stateDiagram-v2
    direction LR
    state "显示与当前回执一致" as Current
    state "顶部显示检查中" as Checking
    [*] --> Current
    Current --> Checking: PF01 回到前台、连接变化或回执到期后核对为检查中
    Checking --> Current: PF02 读到新的有效连接回执
    Current --> Current: PF03 个人库进度通知只更新个人库
    Checking --> Checking: PF04 个人库进度通知只更新个人库
    Current --> Current: PF05 连接变化但显示值未变
    Checking --> Checking: PF06 重复检查仍为检查中且显示值未变
```

| 边 | 从页面和桥接调用读到的证据 |
| --- | --- |
| PF01 | 回执有效期变为 0 后，定时核对读到检查中，顶栏文字退回「检查中」 |
| PF02 | 拿到新的有效连接回执后，顶栏恢复「已验证」并更新详细状态 |
| PF03、PF04 | 连续 12 次个人库进度通知，`pcConnectionStatus` 仍为 0 次，`pcLibraryStatus` 为 12 次，顶栏连接标记没有 DOM 变更 |
| PF05、PF06 | 连接显示值相同的多次核对和重复检查不产生连接标记的 DOM 变更 |

## 连接面板补查状态

打开电脑连接面板会安排几次补查；关闭面板后，还没到点的补查不会再读取连接或个人库状态。

```mermaid
stateDiagram-v2
    direction LR
    state "面板关闭，没有待执行补查" as Closed
    state "面板打开，补查计时中" as Pending
    [*] --> Closed
    Closed --> Pending: PF07 打开连接面板
    Pending --> Pending: PF08 补查到点刷新一次
    Pending --> Closed: PF09 关闭连接面板取消未到点的补查
```

| 边 | 从页面和桥接调用读到的证据 |
| --- | --- |
| PF07 | 打开连接面板后安排三次补查，并读取一次当前连接和个人库状态 |
| PF08 | 补查到点时读取一次连接和个人库状态，面板仍打开 |
| PF09 | 关闭连接面板后取消未到点的计时；再触发旧回包也不增加读取次数 |

反例对照：把一条个人库进度观察的状态改错或漏掉 PF06，状态机校验会报出本文档对应的边编号，确认调用次数和显示状态都来自实际页面。
