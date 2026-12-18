# 本机快速候选：只重建改动的那条道

日常改一行 Kotlin 或一个页面时，你不需要等完整发布门禁。在开发机上运行：

```
bash dev/release/release.sh quick              # 只跑改动涉及的道
bash dev/release/release.sh quick --desktop-only
```

它仍然先冻结源码，然后按改动选择要跑的道（desktop、android、windows-package、frontend、models），并行执行，最后合成一个**快速候选**。这个候选能装在本机试用，但它的回执明确写着 `"gate": {"outcome": "not-run"}`，并列出这次真正跑了哪些道。`prepare` 会拒绝它，并提示改用 `ship`。要发到 Beta/Stable，仍然运行完整门禁的 `ship`，它产生的是**封存候选**。

`release.sh try` 构建快速候选时传入 `--defer-checks`：只编译桌面分发、生成页面资源并打出 Windows 安装包，不在安装前跑 `frontend` 道（快速界面与安装包 HTTP）和 Windows 真机检查；候选记录保留 `webAssets` 和 `checks`（三组均为 `not-run`），装好本机后才用 `channels.sh quick-checks` 和 `quick-gate` 在冻结源码与已打包 ZIP 上补跑，并把每组结果和日志写回候选记录与 `beta/try.json`。封存路径（`internal`/`ship`）不读取这些试装结论，缺证据或试装失败时照旧重新运行全部检查，不会放行。

两种候选永远不混用：

| | 快速候选（quick） | 封存候选（internal / ship） |
| --- | --- | --- |
| 代码门禁 | 不跑完整 `:verifyRelease` | 在整份冻结源码上完整通过 |
| 回执 | `gate.outcome = not-run`，列出跑过的道 | `gate.outcome = passed` |
| 能装本机 | 能 | 能 |
| 能 prepare | 拒绝，提示运行 `ship` | 允许 |
| 记录位置 | `~/.local/state/reduction/channels/internal/quick/` | `~/.local/state/reduction/channels/internal/<候选摘要>/` |

## 总图

实线是常用的成功路径；虚线是跳过、复用或失败后的去向。

```mermaid
flowchart TD
  S0["当前工作树"]
  S1["源码已冻结<br/>候选摘要固定"]
  S2["复用已有候选<br/>不再构建"]
  S3["已选道"]
  S4["道已运行"]
  S4R["复用上一候选的产物"]
  S5["汇合产物"]
  F["候选失败<br/>指出道名和日志"]
  S6["快速候选<br/>gate=not-run"]
  S6D["desktop-only 快速候选<br/>没有 android 道"]
  S8["封存候选<br/>完整 :verifyRelease 通过"]
  R["拒绝：请运行 ship"]
  P["Beta / Stable"]

  S0 ==>|IC02 冻结成功| S1
  S0 ==>|IC01 同一源码已有候选| S2
  S1 ==>|IC03 没有上一候选，选全部道| S3
  S1 ==>|IC04 对比上一候选，用改动路径选道| S3
  S3 -.->|IC05 有未知路径，改成全部道| S3
  S3 ==>|IC06 选中的道| S4
  S3 -.->|IC07 未选中且输入哈希相同| S4R
  S3 -.->|IC08 未选中但输入哈希不同| S4
  S4 ==>|IC09 全部通过| S5
  S4 -.->|IC10 任一道失败| F
  S5 ==>|IC12 普通 quick| S6
  S5 ==>|IC11 --desktop-only| S6D
  S6 -->|IC14 prepare| R
  S0 ==>|IC16 internal / ship| S8
  S8 -->|IC13 准备与发布| P
  style S6 fill:#184e50,stroke:#103e40,color:#ffffff,stroke-width:3px,font-weight:bold
  style S6D fill:#184e50,stroke:#103e40,color:#ffffff,stroke-width:3px,font-weight:bold
  style S8 fill:#184e50,stroke:#103e40,color:#ffffff,stroke-width:3px,font-weight:bold
  style R fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454
  style F fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454
```

## 逐条边

| 边 | 从 → 到 | 判断依据（实际证据） |
| --- | --- | --- |
| IC01 | 工作树 → 复用 | 当前 `source_archive.inventory` 的摘要等于已有候选摘要，且该候选的 `source.tar`/产物通过存储校验 |
| IC02 | 工作树 → 已冻结 | `write_source_archive` 成功，`source.tar` 摘要写入 `stage.json` |
| IC03 | 已冻结 → 选道 | 没有可对比的上一候选（或读不到它的 `source.tar`），返回全部道 |
| IC04 | 已冻结 → 选道 | 对比上一候选 `source.tar` 的逐文件哈希和本次 inventory，`lanes.lanes_for(改动路径)` |
| IC05 | 选道 → 选道 | 任一改动路径不在声明表里，返回全部道；绝不猜测“没有道” |
| IC06 | 选道 → 运行 | 该道被选中，或 `--desktop-only` 以外的依赖需要它 |
| IC07 | 选道 → 复用 | 该道未选中，且上一候选记录的 `laneInputs[道]` 等于本次计算值 |
| IC08 | 选道 → 补跑 | 该道未选中，但 `laneInputs[道]` 不同（复用的产物会与当前源码不一致） |
| IC09 | 运行 → 汇合 | 所有需要产物的道都成功；Gradle 各道共用一次调用，其余道并行 |
| IC10 | 运行 → 失败 | 任一道抛错：`last-failure.json` 写入道名、日志路径，候选目录不产生 |
| IC11 | 汇合 → desktop-only 候选 | 传入 `--desktop-only`：不跑也不需要 android 道，回执 `desktopOnly = true` 且没有 `android` 字段 |
| IC12 | 汇合 → 快速候选 | 写 `candidate.json`，`quick = true`、`gate.outcome = not-run`、`lanes`/`reused` 与 `laneInputs` 完整 |
| IC13 | 封存候选 → 准备 | 既有 `prepare` 契约不变；只有 `gate.outcome = passed` 的封存候选能通过 |
| IC14 | 快速候选 → 拒绝 | `prepare` 读到该候选或封存记录指向的快速候选，任何构建前拒绝，提示运行 `ship` |
| IC16 | 工作树 → 封存 | `internal`/`ship` 仍在整份冻结源码上跑完整 `:verifyRelease`，回执 `passed` |
| IC17 | 封存候选 → prepare 复用 | 候选记录的 `desktopDistribution.sourceId` 等于本次候选摘要，且 `desktop-distribution.tar` 摘要通过 |
| IC18 | 封存候选 → prepare 重建 | 没有记录、来源 id 不同或 tar 摘要不符：重跑 `:installDist`，不猜复用 |
| IC19 | prepare 复用/重建 → Android/Windows | 复用成功时 Gradle 只跑 Android 盖章，Windows 仍在 Beta 包上打包验收；重建时保留 installDist 和 Beta 门禁任务 |

## 道和路径的对应

`dev/release/lanes.py` 里有一张声明的路径前缀表。一个改动路径可以同时属于多条道；没有匹配的路径直接返回全部五条道。

| 道 | 典型路径 | 产物 |
| --- | --- | --- |
| `models` | `dev/build/models/`、模型清单 | 语音模型输入哈希 |
| `desktop` | `shared/`、`runtime/`、`plugin/`、`platform/desktop-common/` 等 Kotlin/JVM 源码与打包配置 | 桌面分发（`lib/desktop.jar`） |
| `android` | `platform/android/`、`device/android/` | 内部 APK |
| `windows-package` | `platform/windows/`、`device/windows/`、Windows 打包脚本 | Windows ZIP 与 `windows-receipt.json` |
| `frontend` | `shared/web/`、`plugin/skin/`、`dev/checks/` 前端检查 | 安装包 HTTP 检查与快速 UI 回执 |

`windows-package` 的输入哈希包含 `desktop` 的输入，因为 Windows 包内嵌桌面 JAR；桌面一变，Windows 包必须重打，本机安装才会带上这次改动。`frontend` 的输入只算前端自己的路径：只改 Kotlin 时跳过完整前端验收，沿用上一候选的验收产物（快速候选本来就不声称前端门禁已通过）。

## 并行和日志

- Gradle 各道（`desktop`、`android`）合并成**一次** Gradle 调用，任务的并集一次跑完，避免两个 Gradle 进程争同一个 daemon。
- `frontend` 和 `windows-package` 各自在独立线程/子进程中运行，彼此并行；它们都不再启动第二个 Gradle。
- 每条道有自己的日志：`internal/quick/build-runs/<候选摘要>/<运行ID>/<道>.log`。
- 每条道有自己的 `timing.phase("quick.<道>")`。失败信息包含道名和日志路径。

## 哪些道会复用

“未选中的道直接拿上一候选的产物”只在安全时成立：

1. 上一候选记录了这个道的输入哈希；
2. 本次源码算出的输入哈希与它相同。

否则该道补跑。没有上一候选、上一候选来自 `internal`（它没记录 `laneInputs`）、或读不到上一候选的源码时，未选道也会补跑，宁慢勿错。

## 快速候选回执长什么样

```json
{
  "candidate": "<源摘要>",
  "quick": true,
  "gate": {"task": ":verifyRelease", "outcome": "not-run"},
  "desktopOnly": false,
  "lanes": ["desktop", "windows-package"],
  "reused": ["android", "frontend"],
  "laneInputs": {"desktop": "...", "android": "...", "windows-package": "...",
                 "frontend": "...", "models": "..."},
  "windowsName": "Reduction-Windows-x64-v1.2.3.zip",
  "windowsReceiptSha256": "...",
  "desktopJarSha256": "..."
}
```

`prepare` 不把 `not-run` 当通过。它在任何签名或运行产物之前拒绝，并输出要运行的 `ship` 命令。

## build once：一份源码只编译一次

`internal` 已经为同一份冻结源码编译过桌面分发、跑过完整 `:verifyRelease`。`prepare` 今天把源码再解包一次，重新跑 `:installDist`、Android 编译和 Beta 测试，只有版本号、渠道、签名不同。这里把能安全复用的部分留下来：

- `internal` 在封存候选里多存一份 `desktop-distribution.tar`，就是 `:platform:windows:installDist` 的输出目录（`platform/windows/build.gradle.kts:39-43`、`dev/build/source-manifest.gradle.kts:40-60`）。它只含源码清单和源码摘要，不含发布版本号或渠道。
- `prepare` 用候选摘要作为键：候选记录里的 `desktopDistribution.sourceId` 等于这次要准备的候选、且 tar 摘要对得上，就把这份目录解到解包源码的同一路径，并告诉 `android_publish.py` 不要重跑 `:installDist`（`channels.py:473-478`、`android_publish.py:251-256`）。
- 对不上（旧候选没有记录、摘要不同、来源 id 不同）就照旧重跑 `:installDist`，宁慢勿错。

```mermaid
flowchart LR
  C["封存候选<br/>desktopDistribution.sourceId"]
  Q["候选摘要相同<br/>tar 摘要通过"]
  R["解出桌面分发<br/>不跑 :installDist"]
  N["没有可复用记录<br/>或来源 id 不同"]
  B["重跑 :installDist<br/>和完整盖章"]
  A["Android 盖章<br/>assembleBeta/Release"]
  W["Windows 打包<br/>在 Beta 包上验收"]
  C ==>|IC17 摘要与来源 id 相同| Q
  Q ==>|IC19 复用| R
  C -.->|IC18 不匹配| N
  N -.->|IC19 重建| B
  R ==> A
  B ==> A
  A ==> W
```

### 清单：prepare 重新构建的产物

| 产物 | 构建入口 | 版本/渠道在里面吗 | 处理 |
| --- | --- | --- | --- |
| 语音模型输入 | `channels.py:469-472` → `internal_build.materialize_inputs`（`internal_build.py:71`），由 `fetch-models.sh --offline` 落地 | 不在；内容由 `sealedInputs` 哈希固定 | 继续从本机缓存校验后落地，不重复下载 |
| Web 资源 | 根 `build.gradle.kts:348` 的 `assembleWebAssets` | 不在；只由 `dev/build/web-layout.json` 与页面源码生成 | 随 Gradle 任务输入复用；桌面 JAR 里也带一份 |
| 桌面分发 `desktop.jar` 及 `lib/` | `:platform:windows:installDist`（`android_publish.py:251-253`，`internal_build.py:142-147`） | 不在；`platform/windows/build.gradle.kts:39-43` 只把 `writeTraceVersion` 的源码清单/源码摘要打进资源，`dev/build/source-manifest.gradle.kts:40-60` 不写发布版本 | **复用**：封存候选保留 installDist 输出，按候选摘要解回 |
| Android APK 的类 | `:platform:android:assembleBeta/Release`（`android_publish.py:251`） | **在**：`platform/android/build.gradle.kts:23-24,87-89` 把 `versionName`/`versionCode` 写进 `BuildConfig`，`:89,123-126` 写 `UPDATE_MANIFEST_URL`；`AndroidBridge.kt`（getAppInfo）、`UpdateController.kt:37` 读这些常量 | **保留重建**：版本和渠道编译进类，不绕过 |
| Android Beta 单测与 lint | `android_publish.py:254-256` 的 `testBetaUnitTest`/`lintBeta` | 不是产物；是门禁检查 | 复用桌面分发时跳过；完整 `:verifyRelease` 已在 `internal` 跑过一次（`build.gradle.kts:51-72`） |
| Windows 基座（`bundle/`） | `windows_candidate.py:198` → `run-windows-candidate.ps1:173` → `build-windows-package.ps1` | 只有 `release-id.txt`（版本，`build-windows-package.ps1:72`）和 `release-manifest.json`（渠道/版本，`bundle_windows_cards.py:705-713`）带版本，其余文件是同一份源码的字节 | **重新打包**：在 Beta 包上重写 release id/清单并跑验收 |
| Android 发布清单、补丁、回执 | `android_publish.py:270-289` | 在：版本、渠道、签名、patch 起点 | 每次重新盖章 |
| Windows 验收 | `windows_candidate.py:181-196` | 不在；只验证最终 ZIP | 在 **Beta** 包上运行 |

结论：只有桌面分发能整块复用；Android 因为版本编译进类而保留重建，Windows 只重做打包/盖章这一步。`internal` 里的完整 `:verifyRelease` 仍然一份源码只跑一次。

## 验收

- `dev/release/lanes.py` 的每一行和未知路径回退都有单元测试。
- 状态图的每条边在 `dev/release/test_internal_build.py` / `test_release_entry.py` 里有以边编号命名的测试。
- 快速候选被 `prepare` 拒绝，错误信息提示 `ship`。
- 输入哈希相同的未选道复用，不同则补跑。
- 任一道失败时候选不出现，失败记录指出道名和日志。
- 封存路径（`internal`/`ship`）的测试保持原样通过。
