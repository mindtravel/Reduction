状态: 完成

## 改动文件

- dev/checks/integration/delivery-benchmarks/build.gradle.kts

## 实现说明

新增 `verifyDeliveryBenchmarkClasspath` 校验任务，从该模块 `configurations.runtimeClasspath` 的实际解析结果中取出 project 组件，映射为去掉前导冒号和 `plugin:` 前缀的 Gradle 项目名；第三方 jar 因不是 `ProjectComponentIdentifier` 直接放行。允许列表写成常量，来源注释指向 `docs/overview/plugin-architecture.md` 的「最小组装」一节。

`runDeliveryBenchmark` 已增加 `dependsOn(verifyDeliveryBenchmarkClasspath)`，门禁先于基准执行（dry-run 已确认顺序）。未修改任何依赖。

## 验证命令与输出

### 1. 门禁任务（当前按预期失败，列出多余模块）

```bash
. dev/build/env.sh && ./gradlew :dev:checks:integration:delivery-benchmarks:verifyDeliveryBenchmarkClasspath --console=plain
```

最后输出：

```text
> Task :dev:checks:integration:delivery-benchmarks:verifyDeliveryBenchmarkClasspath FAILED

FAILURE: Build failed with an exception.

* What went wrong:
Execution failed for task ':dev:checks:integration:delivery-benchmarks:verifyDeliveryBenchmarkClasspath'.
> Delivery benchmark classpath contains modules outside the minimal plugin set:
    - app:desktop-superagent-host
    - harness:shared
    - harness:superagent:desktop
    - harness:superagent:host
    - model:support
    - platform:desktop-common
    - platform:wsl
    - standard:agent-company
    - standard:cards:format
    - standard:cards:privacy
    - standard:cards:tools
    - tool:support
  Allowed modules: data, harness:superagent:core, harness:superagent:runtime, logging, model:deepseek, skill, standard:cards, standard:chat, standard:settings, tool:search, tool:workspace; prefixes: runtime:, logging:

* Try:
> Run with --stacktrace option to get the stack trace.
> Run with --info or --debug option to get more log output.
> Run with --scan to get full insights.
> Get more help at https://help.gradle.org

BUILD FAILED in 1m 5s
99 actionable tasks: 63 executed, 32 from cache, 4 up-to-date
```

### 2. Kotlin 脚本编译

```bash
. dev/build/env.sh && ./gradlew :dev:checks:integration:delivery-benchmarks:compileKotlin --console=plain
```

最后输出：

```text
> Task :dev:checks:integration:delivery-benchmarks:compileKotlin UP-TO-DATE

BUILD SUCCESSFUL in 2s
87 actionable tasks: 2 executed, 85 up-to-date
```

### 3. 门禁先于基准执行（dry-run）

```bash
. dev/build/env.sh && ./gradlew :dev:checks:integration:delivery-benchmarks:runDeliveryBenchmark --dry-run --console=plain
```

输出末尾：

```text
:dev:checks:integration:delivery-benchmarks:classes SKIPPED
:dev:checks:integration:delivery-benchmarks:verifyDeliveryBenchmarkClasspath SKIPPED
:dev:checks:integration:delivery-benchmarks:runDeliveryBenchmark SKIPPED

BUILD SUCCESSFUL in 1s
4 actionable tasks: 4 up-to-date
```

## 当前多出的模块清单（待办，未改依赖掩盖）

- app:desktop-superagent-host
- harness:shared
- harness:superagent:desktop
- harness:superagent:host
- model:support
- platform:desktop-common
- platform:wsl
- standard:agent-company
- standard:cards:format
- standard:cards:privacy
- standard:cards:tools
- tool:support

说明：`standard:agent-company` 由 `app:desktop-superagent-host` 传递引入（`app/desktop-superagent-host/build.gradle.kts:43`），与设计文档「删除 agent-company」的描述不一致，留待后续依赖收敛处理。

## 未做/越界

- 未修改任何依赖来让现有 classpath 通过门禁；多余模块按要求只记录在案。
- 未改提示词、README、上游原型和发版脚本；未提交、未建分支。
