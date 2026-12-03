# 设备插件解耦结果

## 改动

- 将 `plugin/standard/voice` 中的共享实时语音契约整体移到 `runtime/api` 已有的 audio 包：
  `runtime/api/src/audio/RealtimeVoice.kt`
  - `RealtimeVoiceSession`、`RealtimePlaybackClock`、`RealtimeModel`、`RealtimeVoiceBinding`、`RealtimeVoiceCatalog`、`VoiceModelSelection`
  - 仅移动共享接口、数据类和选择/注册胶水；OpenAI 协议实现 `GptRealtimeSession`、`OpenAiRealtimeVoice` 仍留在 `:plugin:standard:voice`。
- `:plugin:standard:voice` 与 `:plugin:device:desktop-capture` 都只依赖 `:runtime:api` 中的契约。
- 删除 `plugin/device/desktop-capture/build.gradle.kts` 的 `api(project(":plugin:standard:voice"))`。
- 更新 voice 实现、catalog 测试、desktop-capture 源码与测试、桌面宿主装配的 import，以及 voice README 中的契约链接。
- `dev/checks/integration/module-boundaries.mjs` 增加设备插件规则：
  `:plugin:device:*` 只能依赖 `:runtime:*`、`:logging:*`、`:data` 和自身 `:plugin:device:*` 子树。
- `dev/checks/integration/module-boundaries.test.mjs` 增加标准插件依赖被拒绝的用例，以及 runtime/logging/data/同族依赖仍被允许的正向用例。

## 验收

### 1. 编译与 voice 测试

命令：

```sh
. dev/build/env.sh && ./gradlew :plugin:device:desktop-capture:compileKotlin :plugin:standard:voice:compileKotlin :plugin:standard:voice:test --console=plain
```

输出末尾：

```text
> Task :plugin:device:desktop-capture:compileKotlin
> Task :plugin:standard:voice:compileTestKotlin
> Task :plugin:standard:voice:compileTestJava NO-SOURCE
> Task :plugin:standard:voice:testClasses UP-TO-DATE
> Task :plugin:standard:voice:test

BUILD SUCCESSFUL in 1m 26s
38 actionable tasks: 36 executed, 2 from cache
```

### 2. module-boundaries 测试

命令：

```sh
node --test dev/checks/integration/module-boundaries.test.mjs
```

输出末尾：

```text
✔ refactor-boundary: a device plugin cannot depend on a standard plugin (1.233134ms)
✔ refactor-boundary: a device plugin keeps runtime, logging, data and sibling dependencies (1.558024ms)
...
ℹ tests 81
ℹ suites 0
ℹ pass 81
ℹ fail 0
ℹ cancelled 0
ℹ skipped 0
ℹ todo 0
ℹ duration_ms 535.750884
```

### 3. 设备插件不再引用标准插件

命令：

```sh
git grep -n "standard:voice\|standard.voice" -- plugin/device
```

输出：

```text
(无输出，退出码 1)
```

## 补充验证

- `:plugin:device:desktop-capture:test` 与 `:app:desktop-host:compileKotlin` 均通过，确认测试和桌面宿主装配的 import 未破坏。
- 额外尝试 `verifyPluginBoundaries` 时，本环境因缺少 `platform/android/libs/sherpa-onnx-arm64.aar` 未完成；单独 `--declarations` 还暴露当前分支已有的 `:plugin:standard:cards:tools` 测试依赖边界报错，均与本次设备插件改动无关。

## 备注

仓库中未找到 `docs/dev/delegated-agents.md`（`git log --all` 也无该路径），本次按 `AGENTS.md` 执行。
