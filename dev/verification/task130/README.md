# task130 独立复核材料：按 108 / 1.0.77 重建

中文 · [English](README.en.md)

生成时间：2026-11-21T17:27Z 左右（Asia/Shanghai 2026-11-22 01:27 左右）
仓库：`/home/mindtravel/Reduction`
隔离构建目录：`/tmp/opencode/task130-src`（不属于仓库，未提交）

## 依据

### 1. 源码快照标识

构建取自当时的**未提交工作树**，不是干净 tag，也不是 `HEAD`：

- `HEAD`：`74742fe986929a208701a85723417d065c62cea9`
  - 文件：`source/head.txt`
- 已跟踪改动的快照对象：`a42cad917cb30af13c12db43c779e70f2e74b0c9`
  - 由 `git stash create 'task130 source snapshot'` 生成；不改变工作树。
  - 文件：`source/stash-create.txt`
- `git diff --binary HEAD`：8835 行，502K
  - SHA-256：`38bb29a7fc96a1941ee281bec419f218ca6e57dcff8e35a68d81ab5c3ae9d4fd`
  - 文件：`source/source-changes.patch`、`source/source-changes.patch.sha256`
- 未跟踪源码：83 个文件
  - 逐文件哈希：`source/untracked-files.sha256`
  - 文件内容归档：`source/untracked-source.tar.gz`
  - 归档 SHA-256：`0278a879573fef3c985d8cd446d65a78c7b045cb442d33ee746ee30be7819f04`
  - 归档 SHA-256 文件：`source/untracked-source.tar.gz.sha256`
- 参与构建的源码清单：596 个文件
  - `source/source-files.sha256`
- 快照时的 `git status`：`source/git-status.txt`

复现快照的标识组合是：

```text
HEAD 74742fe986929a208701a85723417d065c62cea9
+ stash-object a42cad917cb30af13c12db43c779e70f2e74b0c9
+ source-changes.patch sha256 38bb29a7fc96a1941ee281bec419f218ca6e57dcff8e35a68d81ab5c3ae9d4fd
+ untracked-source.tar.gz sha256 0278a879573fef3c985d8cd446d65a78c7b045cb442d33ee746ee30be7819f04
```

### 2. 隔离副本与构建命令

隔离副本用 `rsync` 从仓库复制，排除 `.git/`、`dist/`、`app/build/`、`desktop/build/`、`.gradle/`、`.kotlin/`、`local.properties`、`local.env`、`.models/`。`local.env` 未带入，构建环境由命令显式给出。

实际命令：

```bash
cd /tmp/opencode/task130-src
export JAVA_HOME=/mnt/d/tools/jdk-17/usr/lib/jvm/java-17-openjdk-amd64
export ANDROID_HOME=/mnt/d/android-sdk
export ANDROID_SDK_ROOT=/mnt/d/android-sdk
export GRADLE_USER_HOME=/mnt/d/gradle-home
/mnt/d/tools/gradle-8.9/bin/gradle --no-daemon --console=plain \
  -I /mnt/d/tools/reduction-init.gradle.kts \
  -PappVersionCode=108 -PappVersionName=1.0.77 \
  -PupdateManifestUrl=http://8.136.241.1/dsassist/manifest.json \
  :app:testReleaseUnitTest :app:lintRelease :desktop:test :desktop:installDist :app:assembleRelease
```

原始输出：`logs/build-and-tests.log`

构建结果原文：

```text
BUILD SUCCESSFUL in 3m 8s
65 actionable tasks: 48 executed, 17 from cache
```

`desktop:test` 的结果是 `NO-SOURCE`，即 `desktop` 模块本身没有测试源；桌面分词与派发另用直接调用桌面产物的检查，见第 6、7 节。

### 3. 新包与哈希

新构建的 release APK：

- 仓库内保存路径：`artifacts/Reduction-v1.0.77-task130-rebuild.apk`
- 大小：`49,643,115` 字节
- SHA-256：`cc821de5bdcc79c0494952014b5426a0c5af49a49755ccca767cbf99e873c0d7`
- 哈希文件：`artifacts/Reduction-v1.0.77-task130-rebuild.apk.sha256`
- Gradle 输出元数据：`artifacts/output-metadata.json`
- 包名：`com.mindtravel.deepseekassistant`
- versionCode：`108`
- versionName：`1.0.77`
- 签名：APK Signature Scheme v2 验证通过；证书 SHA-256 `49199ccce2bd7ded1a17d7128137b55d73fa8eb3699e306709d59644b1df5087`
  - 原文：`comparison/new-apk-signature.txt`
  - badging：`comparison/new-apk-badging.txt`

桌面端产物也一并保存：

- 目录：`artifacts/desktop-install/`
- `desktop.jar` SHA-256：`6a2db60e484b7df954a06f3885f9be73cb9d7f44126de8dea245cf2cc13282e8`
- 启动脚本 SHA-256：`e09ddd456293f24b98ece1c21c40ff2610e18ce5bb880374f5973fe18489d7e0`

### 4. release 单测

任务：`:app:testReleaseUnitTest`

汇总文件：`reports/test-summary.txt`

原文：

```text
suite=app:testReleaseUnitTest
files=44 tests=269 failures=0 errors=0 skipped=2
```

跳过的两项：

```text
com.mindtravel.reduction.hardware.update.UpdateFlowTest :: patchFromTheInstalledApkYieldsThePublishedApk
com.mindtravel.reduction.feature.chat.model.tools.PictureReturnLiveTest :: theAssistantSeesThePictureASubAgentLeft
```

与任务直接相关的套件：

```text
com.mindtravel.reduction.model.chat.DeepSeekTokenizerTest: tests=1 failures=0 errors=0 skipped=0
com.mindtravel.reduction.feature.voice.SentenceSplitterTest: tests=7 failures=0 errors=0 skipped=0
com.mindtravel.reduction.feature.chat.model.ContextBudgetTest: tests=9 failures=0 errors=0 skipped=0
com.mindtravel.reduction.feature.chat.model.tools.AgentHarnessTest: tests=28 failures=0 errors=0 skipped=0
com.mindtravel.reduction.feature.chat.model.tools.ToolRegistryTest: tests=6 failures=0 errors=0 skipped=0
com.mindtravel.reduction.feature.chat.model.tools.AgentActivityTest: tests=2 failures=0 errors=0 skipped=0
```

原始 XML：`reports/test-results/`（44 个文件）

### 5. lint

任务：`:app:lintRelease`

汇总文件：`reports/lint-summary.txt`

原文：

```text
0 errors, 2 warnings (2 warnings filtered by baseline lint-baseline.xml)
```

两条 warning 均来自已有的 `setJavaScriptEnabled` 检查：

- `app/src/main/java/com/mindtravel/reduction/ui/overlay/CardOverlay.kt:178`
- `app/src/main/java/com/mindtravel/reduction/hardware/web/CardPageRenderer.kt:52`

HTML/TXT/XML 原文：`reports/lint/`

### 6. 桌面分词验证（直接调用桌面产物）

检查程序：`source/DesktopTokenizerCheck.java`
编译/运行类路径来自隔离构建的 `desktop/build/install/reduction/lib/*`，即实际桌面发行包。

命令：

```bash
cd /tmp/opencode/task130-src
export JAVA_HOME=/mnt/d/tools/jdk-17/usr/lib/jvm/java-17-openjdk-amd64
CP='desktop/build/install/reduction/lib/*'
$JAVA_HOME/bin/javac -cp "$CP" -d /tmp/opencode/task130-checks \
  /tmp/opencode/task130-checks/DesktopTokenizerCheck.java
$JAVA_HOME/bin/java -cp "/tmp/opencode/task130-checks:$CP" DesktopTokenizerCheck
```

原始输出：`logs/desktop-tokenizer-direct.log`

原文节选：

```text
Hello! -> [19923, 3]
你好，Reduction -> [30594, 303, 14238, 23003]
API 费用 1234567890 元。 -> [21276, 223, 9830, 223, 6895, 18009, 25744, 18, 223, 1673, 320]
é  👍🏽\n\n  北京大学生。 -> [71, 17793, 223, 102527, 40965, 124, 271, 262, 6127, 18758, 320]
<think>abc</think> <｜User｜> -> [128821, 32372, 128822, 223, 128803]
银行行长说：重复重复重复。 -> [6487, 96953, 872, 768, 16761, 16761, 16761, 320]
```

这些 ID 与 `DeepSeekTokenizerTest` 中官方 tokenizer 的参考值一致。

### 7. 桌面派发验证（直接调用桌面产物）

检查程序：`source/DesktopDispatchCheck.java`
使用桌面产物里的 `AgentHarness`、`LocalShell`、`RunAgentTool`、`AgentRuns` 和 `AgentWorkflow`，外加一个假 launcher：`start` 返回 `RUN t1`，`status` 读取假的 status 文件。

命令：

```bash
cd /tmp/opencode/task130-src
export JAVA_HOME=/mnt/d/tools/jdk-17/usr/lib/jvm/java-17-openjdk-amd64
CP='desktop/build/install/reduction/lib/*'
$JAVA_HOME/bin/javac -cp "$CP" -d /tmp/opencode/task130-checks \
  /tmp/opencode/task130-checks/DesktopDispatchCheck.java
$JAVA_HOME/bin/java -cp "/tmp/opencode/task130-checks:$CP" DesktopDispatchCheck
```

原始输出：`logs/desktop-dispatch-direct.log`

原文：

```text
START -> 【已派发】任务 1：大任务\n它在电脑上后台运行。现在就回复用户，不要等它；之后用 action=status 查进度和结果。
STATUS(running) -> 【进行中】任务 1：大任务\n已执行 0 步：
STATUS(done) -> 【完成】任务 1\n做完了。
START(failing launcher) -> 派发失败：harness：电脑上没有 bwrap，无法隔离运行
```

### 8. 旧包对比

旧包仍在仓库 `dist/` 中：

- 路径：`dist/Reduction-v1.0.77.apk`
- 大小：`48,785,257` 字节
- SHA-256：`1b5faee8168125293d4170781afa809f88f9e44979add7d80a7773f482df3959`
- 与 `dist/manifest.json`、`dist/SHA256SUMS.txt` 中的记录一致
- 原文：`comparison/old-package.sha256`、`comparison/old-manifest.json`、`comparison/old-SHA256SUMS.txt`
- badging：`comparison/old-apk-badging.txt`
- 签名：`comparison/old-apk-signature.txt`

新旧包对比：

- badging 差异为空：`comparison/badging.diff`
- 包名、versionCode、versionName、sdkVersion、targetSdkVersion 相同
- 签名证书相同，均为 v2 签名
- APK 条目对比：`comparison/apk-entry-diff.txt`

条目对比原文摘要：

```text
entries old=854 new=860 same=838 changed=16 only_old=0 only_new=6
```

变化的条目：

```text
META-INF/version-control-info.textproto
assets/css/app.css
assets/dexopt/baseline.prof
assets/dexopt/baseline.profm
assets/index.html
assets/js/app.js
assets/js/components/html/index.js
assets/js/core/settings-defaults.js
assets/js/features/agents/activity.js
assets/js/features/cards/cards.js
assets/js/features/chat/pictures.js
assets/js/features/settings/settings-store.js
assets/js/features/settings/settings.js
assets/js/ui/ui.js
classes.dex
classes2.dex
```

新增的条目：

```text
assets/css/skins.css
assets/js/components/html/source.js
assets/js/core/appearance.js
assets/js/features/chat/author.js
deepseek/LICENSE.txt
deepseek/v4.bpe.gz
```

新旧 SHA-256 不同是预期内的：两者来自不同源码快照。新包包含旧包没有的 `deepseek/v4.bpe.gz` 和 `deepseek/LICENSE.txt`，同时 `classes*.dex` 与多项前端资源不同。

### 9. 没有发布，没有改产品源码和 dist

- 没有运行 `tools/release/publish.sh`。
- 没有调用上传、scp、ssh 发布逻辑。
- 所有构建在 `/tmp/opencode/task130-src` 中进行。
- 原始 `app/`、`desktop/src/`、`dist/` 没有被本次构建写入。
- 本次新增内容只在 `verification/task130/`。
- 旧包哈希在构建前后一致：`1b5faee8168125293d4170781afa809f88f9e44979add7d80a7773f482df3959`。

### 10. 未通过项 / 限制

额外跑了一次仓库已有的桌面端端到端脚本：

```bash
cd /tmp/opencode/task130-src
export JAVA_HOME=/mnt/d/tools/jdk-17/usr/lib/jvm/java-17-openjdk-amd64
CHROME_PATH=/mnt/d/tools/chrome/chrome-linux64/chrome node tools/desktop-check/run.mjs
```

原始输出：`logs/desktop-check.log`

它没有全部通过，失败项原文：

```text
FAIL the assistant knows it is on a computer undefined
FAIL a tool call shows as one line undefined
FAIL the card the assistant wrote is listed, with the task ledger ["计划","sub agent 任务","邮件","微信通知","知乎"]
FAIL cards are kept on this computer undefined
```

这是脚本中旧版界面/提示词断言与当前源码不一致导致的，不能当作本轮构建或分词/派发检查的通过证据；本轮结论只采用第 6、7 节的直接产物检查和第 4 节的单测结果。

## 分析

1. 本次重建的构建配置确认是 versionCode 108、versionName 1.0.77，包名保持 `com.mindtravel.deepseekassistant`，签名证书与旧包一致；这满足“按 108/1.0.77 重建”的版本要求。
2. 新包哈希与旧包不同是正常且被允许的：新包来自 2026-11-21 晚间的未提交工作树，旧包来自 15:05 的 1.0.77 快照。条目对比显示差异集中在 `classes*.dex`、前端资源和新增的 `deepseek/v4.bpe.gz`，说明源码在旧包之后继续发生了变化，新构建不是旧包的逐字节复刻。
3. release 单测 269 项全部通过（2 项按测试自身条件跳过），lint 0 error；分词和派发另有针对性证据：桌面发行包的 tokenizer 输出与官方参考 ID 一致，桌面发行包的 `RunAgentTool` 对假 launcher 能区分“已派发 / 进行中 / 完成 / 派发失败”。
4. 仓库 `dist/` 中仍有 `Reduction-v1.0.77.apk`，且与 manifest 记录一致。因此本次“旧包对比”的基线是这份现存包；如果任务 130 所指的“已失原包”是另一份文件，那么这里只能证明与现存 1.0.77 包的差异，不能证明与那份已失文件逐字节相同。
5. 桌面端到端脚本 `desktop-check` 未通过，说明当前源码与脚本中的旧断言存在偏差；这属于已有检查的维护问题，不能据此判定本次 release 构建失败，也不能用它替代分词/派发验证。需要独立复核者注意这一点。
6. 本次没有发布，也没有改动产品源码和 `dist/`；所有可复核材料都在 `verification/task130/`。
