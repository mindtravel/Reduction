# 本机诊断组件

`logging/diagnostics` 为 Android 和桌面提供同一套事件契约、显式上下文、脱敏存储与完整性核验。Gradle 模块为 `:logging:diagnostics`，包名为 `com.mindtravel.reduction.logging.diagnostics`，使用 Kotlin/JVM 17；只依赖 JDK 与宿主提供的 `org.json`，不依赖应用或设备模块。

- [事件、入口覆盖与状态机规范](../../docs/logging/diagnostics/README.md)：格式版本、调用身份、DL/PX/DR 状态机、完整性与真实观察边界。
- [读取与维护](../../docs/logging/diagnostics/maintenance.md)：本机目录、查询接口、历史保留、恢复和空间预警。
- [工程验证入口](../../docs/overview/engineering-contracts.md#本机诊断与历史保留)：组件测试、宿主回执、浏览器与隔离对话验收。

接入方通过 `DiagnosticContext` 传递身份，通过 `prepare` / `publish` 将诊断事实绑定到所属业务事务。`DiagnosticVerifier` 使用独立业务回读核验已提交事实；诊断组件不批准操作、不替代业务账本，也不重跑业务。

v2 写入独立目录，v1 原件显式只读。事件、证据和报告完整保留；低空间只告警。测试可运行 `bash gradlew :logging:diagnostics:test`，综合验收使用根任务 `:verifyRelease`。各项验收结论以规范中的实际证据为准。
