# SQLite 接口：类型、事务和原生实现

“前一条消息失败三次后允许后一条发送”需要比较整数。把参数 3 绑定为文本 "3"，SQLite 的无列亲和性表达式可能得到不同结果。新接口保留参数和返回值的实际类型，业务 SQL 不再为统一字符串参数补 CAST。

## 接口

共享代码位于 `data/src/storage/sqlite`。`SqliteDatabase` 提供 `withSession`、`transaction`、`afterCommit` 和 `close`；`SqlSession` 提供带参数的 `execute`、`query` 和流式 `scan`。SQL 模板由宿主源码定义，模型工具不接收数据库会话或任意 SQL 能力。

`execute` 用于不返回结果行的语句。SELECT、返回结果的 PRAGMA 等必须用 `query/scan`，两端均拒绝静默丢弃查询结果。提交后回调在连接访问顺序内同步执行；耗时工作由回调入队，不能在其中等待另一个访问同一连接的线程。

| 类型 | 绑定方式 | 返回值 |
| --- | --- | --- |
| null / SqlValue.Null | bindNull / setNull | SqlValue.Null |
| String | bindString / setString | Text |
| Byte、Short、Int、Long | bindLong / setLong | Integer，保留 64 位值 |
| Boolean | 整数 0 或 1 | Integer |
| Float、Double | bindDouble / setDouble，拒绝非有限值 | Real |
| ByteArray | bindBlob / setBytes，复制字节 | Blob，读取时返回副本 |

禁止把字符串自动解释成数字。`SqlRow` 保留 NULL，提供严格的 `text/nullableText/long/real/blob` 访问器；错误类型直接报错。重复列名通过名称读取时报错，可以通过列序号访问。结果行脱离游标后仍可读取。

## 事务状态

`withSession` 不额外开启事务；在事务内调用时使用同一原生连接，事务外按 SQLite 自动提交规则执行。需要多个语句原子完成时调用 `transaction`。

```mermaid
stateDiagram-v2
  state "可访问" as Ready
  state "外层事务" as Outer
  state "嵌套保存点" as Nested
  state "已关闭" as Closed
  [*] --> Ready
  Ready --> Outer: DB01 开始事务
  Outer --> Nested: DB02 进入保存点
  Nested --> Outer: DB03 释放保存点<br/>DB04 回滚保存点
  Outer --> Ready: DB05 提交事务<br/>DB06 回滚事务
  Ready --> Closed: DB07 关闭连接
  Closed --> Closed: DB08 拒绝访问
```

DB01 执行 BEGIN IMMEDIATE。DB03 释放保存点并把回调并入外层，DB04 丢弃本层回调；DB05 完成物理 COMMIT 后运行回调，DB06 整体回滚并丢弃回调。

回调抛错交给报告接口，不撤销已提交的数据。事务外注册的回调立即执行。每个连接串行访问；会话只在当前回调和线程内有效，跨线程或回调结束后的使用直接拒绝。作用域内关闭连接被拒绝；其它线程关闭会等待当前访问完成。

JDBC 与 Android 只实现原生绑定、游标和资源释放，共用 `ManagedSqliteDatabase` 的事务协调。语句、游标和连接都有明确的关闭边界。数据库接口不隐式修改已有文件的 journal mode；新 SuperAgent Store 验明自己的 schema 后显式启用 WAL，连接使用 FULL 同步和有界 busy timeout。

Android 关闭平台特有的 LOCALIZED collator，不让打开空库自动创建 `android_metadata`。业务表和排序规则由应用明确指定，两端打开空库都没有业务表。

## 资源关闭与重试

停止工作区时，数据库先拒绝新的访问，再关闭它持有的原生连接。如果驱动关闭抛错，连接仍由原数据库对象持有；调用方看到失败，可以再次调用 close。不能把“已禁止访问”当作“连接已经释放”。同一次正在执行的关闭由并发调用者共同等待，返回同一个成功或失败结果；失败后的新调用才启动下一次尝试。

~~~mermaid
stateDiagram-v2
  direction LR
  state "可访问" as Open
  state "正在关闭原连接" as Closing
  state "关闭失败且禁止访问" as Failed
  state "原连接已关闭" as Closed
  [*] --> Open
  Open --> Closing: DC01 开始关闭
  Closing --> Failed: DC02 驱动关闭失败
  Failed --> Failed: DC03 拒绝新访问
  Failed --> Closing: DC04 显式重试关闭
  Closing --> Closed: DC05 原连接确认关闭
  Closed --> Closed: DC06 重复关闭已完成
  Closing --> Closing: DC07 并发关闭共同等待<br/>DC08 关闭期间拒绝访问
~~~

事务图的 DB07 仅表示成功关闭。关闭失败后 withSession、transaction 和 afterCommit 都拒绝新工作，不能重新打开连接。并发关闭等待当前尝试，不自行把同一次失败变成另一轮重试。活动 SQL 作用域内仍禁止关闭；其它线程发起关闭仍先等待原作用域结束。

[JDBC 关闭测试](../../../../data/test/JdbcSqliteCloseTest.kt)使用生产 JDBC driver 和真实连接，仅在 driver.close 前注入一次失败或阻塞。DC02/DC05 用同一原生 Connection.isClosed 判定；另一个 JDBC 连接回读已提交的记录。DC07 核对两个实际关闭线程没有提前返回、驱动只被调用一次，失败时两者拿到同一个异常。状态图校验同时拒绝假称连接已关闭、拒绝访问后仍写入、以及并发调用提前成功的反例。

## SuperAgent 接入和验证

新 Store 使用此接口，按照原型保存领域记录、索引、收件回执和副作用队列。存储逻辑不依赖 Windows 或 Android。旧卡片等调用方的数据格式不在此次接口改造中迁移。

测试必须通过真实原生 SQLite，覆盖绑定类型与数值比较、NULL/空文本/0 的区别、BLOB 副本、作用域失效、嵌套回滚、物理提交后回调、回调失败后的持久结果、关闭后拒绝以及重开读回。JDBC 与 Android 使用同一套契约场景；Android 仅编译或使用 JVM stub 不能算原生验证通过。

DB01–DB06 从实际数据库和回调顺序核验；DB07–DB08 核验资源关闭和后续访问失败。SuperAgent 的完整重放同时在内存仓储与 SQLite 上运行。运行回执必须列出实际编译的源码、加载类的位置和输入摘要，不能用工作树文件摘要替代编译输入证明。

共享的 [SQL01–SQL15 场景](../../../../data/testFixtures/sqlite/SqliteContractCases.kt)由 [JDBC 测试](../../../../data/test/JdbcSqliteInterfaceTest.kt)及 [Android 仪器入口](../../../../platform/android/instrumentation/TypedSqliteCheck.kt)调用。数据库本身的 15 项与 SuperAgent 的重放分别计数。

常规工程入口：

```sh
./gradlew :data:test --tests '*JdbcSqliteInterfaceTest'
./gradlew :data:test --tests '*JdbcSqliteCloseTest'
./gradlew :plugin:harness:superagent:runtime:test --tests '*SuperAgent*'
```

开发中也可用 [隔离 Kotlin/JDBC 检查](../../../../dev/checks/plugin/harness/superagent/verify-kotlin-core.ps1)，显式传入 JDK、Kotlin 编译器、依赖目录与新的证据目录。它直接编译当前源码并检查加载类的来源，不代表全仓 Gradle 构建。

Android 独立验证使用 [构建脚本](../../../../dev/checks/data/src/storage/sqlite/build-android-contract.ps1)和 [运行脚本](../../../../dev/checks/data/src/storage/sqlite/run-android-contract.py)：指定已启动的独立模拟器，使用专用测试包，安装后回读 APK 比较摘要，运行同一批源码并导出 JSON，最后卸载该测试包。完整应用中的仪器入口参数为 `case=typed-sqlite`；该入口与独立测试包的验收范围要分开报告。

2026-12-01 的验证：JDBC 侧 77 项全部通过；Android API 35、SQLite 3.44.3 的独立 APK 通过 55 项（15 个数据库契约和两套各 20 个核心重放）。证据分别位于 `D:/Reduction-review/superagent-implementation-20261130/typed-sql-5` 和 `D:/Reduction-review/superagent-implementation-20261130/android-native-2/run`。完整应用和其它 Android 版本尚未由这两份回执验证。

SQL07、SQL09、SQL11 还输出查询结果、提交后回调和关闭拒绝的实际轨迹。[状态图校验器](../../../../dev/checks/data/src/storage/sqlite/verify-state-traces.mjs)读取本文的 DB01–DB08，用通用状态机套件检查两端全部边的覆盖，并验证篡改回滚状态会失败：

```sh
node dev/checks/data/src/storage/sqlite/verify-state-traces.mjs --jvm JVM_EVIDENCE_DIRECTORY JVM_REPORT.json
node dev/checks/data/src/storage/sqlite/verify-state-traces.mjs --android NATIVE_RESULT.json ANDROID_REPORT.json
node dev/checks/data/src/storage/sqlite/verify-state-traces.mjs --close JVM_CLOSE_EVIDENCE_DIRECTORY JVM_CLOSE_REPORT.json
```

本次发现并修复了三个跨端问题：全字符串绑定导致数值比较错误；Android 对有结果 PRAGMA 的调用方式不同；Android 默认本地化配置会给空库添加元数据表。对应契约为 SQL02、SQL14、SQL15。

关闭重试测试另通过 sqliteCloseEvidence JVM 属性输出 DC01–DC08 的真实 JDBC 轨迹。这组关闭故障注入不替代 Android 原生验证。
