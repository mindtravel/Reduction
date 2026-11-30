# 任务管理验收（CM / MG / CN）

本目录把 `docs/plugin/harness/agent-company/management.md` 的 MG、CN 状态机接到真实观察上。
图只提供边和编号；通过检查所需的 `{event, state}` 必须来自 SQLite 行、进程退出、UI 读回或 owner
回执。图自身生成的序列、只有 producer 标记的记录和缺失边都会被拒绝。

## 入口

```sh
# 校验器自身：文档读取、12+12 条边、负对照、synthetic/缺边拒绝
node --test dev/checks/integration/task-management/checker.test.mjs

# 负对照快速自检
node dev/checks/plugin/harness/agent-company/management.mjs --self-test

# 生产观察（由 JUnit 导出 evidence.json 后运行）
node dev/checks/plugin/harness/agent-company/management.mjs --evidence <evidence.json>
```

`evidence.json` 的每条 record 必须带
`observation / actor / at / artifact / sha256`。SQLite 记录还要带 `table / where / expect`，检查器会
重新打开数据库并核对行与 SHA-256。`producerOnly` 或 `synthetic` 永远不通过。

## JUnit 观察生产者

新增测试位于 `plugin/harness/agent-company/jvm/test/management/`，使用真实临时 SQLite；
`ManagementEvidenceExportTest` 把 CN 观察写到
`-Dreduction.managementEvidence=<目录>/evidence.json`（未指定时写到系统临时目录并保留库文件）。
它们尚未接入 Gradle 运行（主线程负责 Gradle）：

```sh
./gradlew :plugin:harness:agent-company:jvm:test \
  --tests '*ManagementQuestionBatchTest' \
  --tests '*ManagementCancellationFactsTest' \
  --tests '*ManagementCrashRecoveryTest' \
  --tests '*ManagementEvidenceExportTest' \
  --tests '*ChiefCancellationNotificationTest'
```

`ManagementServiceContractTest` 在管理服务集成前会红：它要求 `TaskManager`、`ManagementJournal`、
`TaskManagementTools`、Chief registry 中的 `task_*` 声明以及 CN08 的新证据入口。按设计不能靠 skip
或弱化断言发版。

## 覆盖清单

| 组 | 位置 | 说明 |
| --- | --- | --- |
| CM01 | `ManagementQuestionBatchTest.cm01ReadsEveryAuthorizedQuestionAndGlobalScopeWithoutWriting` | 全局 scope、跨页、跨项目不泄露、读取不改表 |
| CM02 | `...cm02ArchiveDoesNotAnswerApproveOrCancelAndKeepsOriginalIdentity`、`...cm02DoneExecutionDoesNotInvalidateItsValidUnansweredQuestion`、`ManagementServiceContractTest` | 归档/恢复、done 不消费未答问题；恢复入口由契约探针守门 |
| CM03 | `...cm03FiftyThreeKeepEightArchivesExact45StableIdsAndExcludesLateQuestion` | 53 保 8、精确 45 个稳定 ID、同名、分页、新问题不进入旧批次 |
| CM04 | `...cm04RepeatedQuestionIdentityDoesNotForkAndVersionsSurviveReopen`、`ManagementServiceContractTest` | 重开/重复身份；同 operationId 换参数由契约探针守门 |
| CM05 | `...cm05ConcurrentArchiveAndLostAckLeaveOneReceiptAfterReopen` | 并发重试、丢 ACK、重开只有一份回执 |
| CM06 | `ManagementCrashRecoveryTest`、`ManagementCrashChild` | 独立 JVM 提交第 17 项后 halt，按 owner 回执续办 28 项 |
| CM07 | `ManagementServiceContractTest` | 撤权/重绑/设备代次入口守门 |
| CM08 | `ManagementCancellationFactsTest.cn02...`、`...cm08LocalExecutorEndIsNotAWorkloadStopForShellCalls` | 请求不等于停止；Shell 工作负载需要独立停止证据 |
| CM09 | `...cn05AndCn09...`、`...cm09LateWaitingAckDoesNotConsumeTheNewerUnknownNotice`、sealed suite | ACK、旧 ACK、重启、迟到 ACK |
| CM10 | `ManagementServiceContractTest.cm10...` | Chief registry 的真实 `task_*` 声明；Staff/Shell 需为 0 的运行时入口待集成 |
| CM11 | `ManagementServiceContractTest.cm11...` | 角色、自身、全局 scope 入口守门 |
| CM12 | `...cm12ArchiveMustBeReadBackBeforeAnyCleanupAndKeepsEight` | 存档读回前清理 0 项，8 条保留身份不丢 |
| CN01/CN02 | `ManagementCancellationFactsTest.cn02...`、`ManagementEvidenceExportTest` | 等待 → 效果未知；新不可变报告 |
| CN03/CN04/CN06/CN12 | sealed `ChiefCancellationNotificationTest`（SHA256 不变） | 不修改、不替代 |
| CN05/CN07/CN09/CN10/CN11 | `ManagementCancellationFactsTest` | 只确认对应版本、重复请求/返回复用观察 |
| CN08 | `ManagementServiceContractTest.cn08...` | 生产尚无“新证据把未知变已知”的入口，保持红 |

## 预期状态

- `node --test .../checker.test.mjs` 当前应全绿。
- `management.mjs --evidence evidence.json` 在管理服务集成前会报告缺少 MG 全部边；CN 导出只记录
  实际出现的新通知版本，所以 CN03 通知缺陷未修前 CN02/CN03/CN05/CN06/CN07/CN08 可能仍缺失。
  这表示生产还没提供相应观察，不是检查器放行。
- sealed `ChiefCancellationNotificationTest` 的 CN03 两项在文档中已记录为当前通知缺陷的失败用例。
