状态: 完成

改动文件:
- plugin/harness/superagent/runtime/src/app/WorkspaceRuntime.kt
- plugin/harness/superagent/runtime/src/app/RuntimeServices.kt
- dev/checks/integration/superagent-runtime/test/SuperAgentStartupPolicySyncTest.kt

改动:
- `WorkspaceRuntime.ready` 在 sessions.ensure 之后、executor.resume/passes.start 之前新增一个同步阶段：取已安装的 `RuntimeSettings`，依次 `await` 式同步 `syncable()` 的每个 Source。单个 `sync` 失败只写入该 Source 的 health（`sync()` 内已有）并额外 `host.observe("policy.sync_failed", ...)`，然后继续下一个，不向 ready 抛错。
- `RuntimeServices` 创建唯一的 `RuntimeSettings` 后调用 `runtime.attachSettings(...)`。Desktop 在 `sourceKinds` 注册 Source 时会构造 `RuntimeServices`，因此 ready 的同步阶段能拿到同一个 Settings 服务，复用 `RuntimeSettings.syncable()/sync(...)`，未新增配置或提示词。
- 新测试构造两个可同步 Source：一个返回新 policy，一个抛 `offline`。断言 ready 成功、两者都被调用、成功者 policy 已保存（`ready` / `1 allowed`）、失败者记为 `sync:bad` `error` 并产生 `policy.sync_failed`、runtime 最终 `ready` 且 passes 可正常 `pump/idle`。

验收命令与结果:
```
$ . dev/build/env.sh && ./gradlew :dev:checks:integration:superagent-runtime:test --console=plain
...
> Task :dev:checks:integration:superagent-runtime:test
BUILD SUCCESSFUL in 23s
73 actionable tasks: 1 executed, 5 from cache, 67 up-to-date
```

为确认新测试实际执行（而非缓存），追加 `--rerun` 只重跑 test 任务:
```
$ ./gradlew :dev:checks:integration:superagent-runtime:test --rerun --console=plain
...
> Task :dev:checks:integration:superagent-runtime:test
BUILD SUCCESSFUL in 15s
73 actionable tasks: 2 executed, 71 up-to-date
```
对应测试回执:
```
testsuite ... SuperAgentStartupPolicySyncTest tests="1" skipped="0" failures="0" errors="0"
testcase  startupSyncsEveryReadySourceAndContinuesWhenOneFails ... time="0.017"
```

上游对应行:
- 仓库内固定原型 `plugin/harness/superagent/panel/ui/upstream/src/app/runtime.ts:208-217`，核心循环在 `:211`：
  `for (const id of this.settings.syncable()) await this.settings.sync(id).catch(() => { /* sync() records its failure in health. */ })`
- 与 `/tmp/upstream/src/app/runtime.ts:211` 一致。该出处已写进 `WorkspaceRuntime.kt` 的注释。

未做/越界:
- 未改提示词、README、上游原型、发版脚本；未提交或建分支。
- 按 AGENTS 额外执行 `npm run test:layout --prefix dev/checks`，它报告 `harness/legacy` 目录不存在等 4 条产品清单失败；与本次改动无关，未修改。

疑点:
- 启动同步依赖 Settings 服务在 ready 期间已安装。生产 Desktop 在 Source 注册时构造 `RuntimeServices`，满足该顺序；已有测试若在 ready 之后才手动创建 `RuntimeSettings`，不会被本次启动同步影响。
- 强制全量重跑（`--rerun-tasks`）时 Kotlin 编译器在本机出现过 `Could not read .../ToolProblem.class` 的内部错误；随后按简报的固定命令重跑成功，非本次源码错误。
