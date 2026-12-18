# 只读审计：Android、发布工具、测试与检查

- 审计对象：worktree `~/reduction-tasks/audit-android-release-tests`，当前分支 `task/audit-android-release-tests`，`HEAD e4370bfd`。基线 `arch/next` 的 tip 已前进到 `19e15749`；本报告只审计当前工作树，不切换分支、不改任何代码。
- 性质：**只读**。没有改、删任何产品代码、测试或脚本，没有运行 Gradle、发布、安装、真实模型；只新增本报告并提交。
- 用户口径：“android、发布、测试只审核不改先，一定不要重复实现，要非常精简”；“我预期代码减少 30-50%”。
- 证据方法：`wc -l`、逐文件读定义与调用点、`git grep`、`git log --all --oneline`、`git show --stat`、`dev/release/stages.json`、`dev/checks/package.json`。
- 行数口径：源码只计代码扩展名（`.kt/.java/.js/.mjs/.cjs/.py/.sh/.ps1/.cs`），测试含 `test/`、`androidTest/`、`testFixtures/`，不含构建产物和大体积 JSON/PNG 夹具（夹具单独说明）。

## 先说结论

1. **Android 基本是平台适配层，不是重复实现。** 大部分子目录只包装 Android API（AudioRecord/AudioTrack/MediaStore/KeyStore/AlarmManager/WebView/SSH）。真正与共享代码重复的集中在 4 处：卡片资产模型、卡片分页切片、Mika 工具声明、KeyStore/迁移小工具，合计约 **350–600 行**。另有 `AccountComputerGateway`（252 行）生产未接线，但它的偏好常量仍被 `AccountWebMessages` 使用，删除前要产品确认。Android 不是把仓库砍掉 30–50% 的杠杆。
2. **发布工具是最大的一块可删冗余。** 至少 8 套“恢复/复用”机制和 2 套完整公网发布器（路由式 `android_transport` 与文件式 `publish_files`）在防同类事故。最小可用流程约 **4,800–5,500 行源码 + 3,000–4,000 行测试**，能从当前 12,981 + 11,542 行砍掉约 **60%**。这两天两次真实事故（旧源码检查点、`runtime/` 命名空间提示词漏冻结）正好暴露的是“检查点身份不只按源码”和“归档用黑名单”两处过度设计。
3. **测试比产品多，但“可安全删”的比例不高。** 132k 行里约 **3.4%（4,500 行）** 可低风险删/并；再合并重复层可到 **10–14k 行**。真正的大头是 **约 120k 行 golden/参考 JSON 夹具**（其中 `policy-conformance.json` 79,397 行、`upstream-conformance.json` 35,226 行），它们不是“测试代码”，但按行数算最影响总量。（后续：这两份上游一致性基准及其生成器已删除。）
4. **离 30–50% 有差距。** 只靠“删重复实现、精简代码”，现实可达约 **−13% 到 −18%**（约 35–50k 行）。要把总量压到 −30% 以上，必须同时处理 golden 夹具（重建/压缩/按需生成）或退役 CI、历史迁移、旧发布路由，而不是继续找产品里的重复类。

---

## 一、Android（`platform/android`）

当前 `platform/android/src` 代码 **14,916 行**（14 个子目录），另有 `instrumentation` **1,642 行**、`test` **8,411 行**。brief 给的 15,381 与本机 `wc -l` 的 14,916 差约 3%，属基线提交差异，下面均用本机实测值。

### 1.1 逐子目录结论

| 子目录 | 行数 | 最接近的共享/桌面实现 | 平台必需？ | 可删/并 | 风险 | 关键证据 |
| --- | ---: | --- | --- | ---: | --- | --- |
| `ui` | 3,857 | `app/desktop-host/src/http/DesktopBridge.kt`、`plugin/standard/ui` 资源、`plugin/standard/cards` 写入 | 基本是 (a)，桥协议有 (b) | 0–20 | 桥方法签名必须与共享页面一致 | `AndroidBridge.kt:9-316` vs `DesktopBridge.kt:44-276` |
| `audio` | 2,598 | `runtime/api/src/audio/*`、`plugin/device/desktop-capture/src/SystemAudio.kt` | (a) | 0–40 | 队列/焦点/资源所有权语义 | `PcmCapture.kt:25-279`、`AudioSessionPolicy.kt:36-569` |
| `voice` | 2,104 | `plugin/standard/voice`（`SpeechController`、`ReplyStreamer`、`EndWords`） | (a) | 30–60（Android 内部重复） | 录音保留/诊断必须一致 | `PushToTalkSession.kt:167-202` 与 `TurnListener.kt:142-157,208` 的 `transcribe`/`stripEndWord` 重复 |
| `sync` | 1,577 | `data/src/sync/**`、`runtime/api/src/workflow/PhoneTaskOperations.kt` | 核心 (a)，`AccountComputerGateway` (b) | 5–10（+252 待确认） | 账户传输/安全语义 | `PhoneSync.kt:276-334` 已复用共享交换；`AccountComputerGateway.kt:14-252` 生产未接线 |
| `update` | 1,075 | `runtime/api/src/host/Hosts.kt`；Python 发布端同 schema | (a) | 0 | 清单 schema 两端漂移 | `UpdateManifest.kt:5-42` vs `dev/release/release_protocol.py:58-73` |
| `pc` | 986 | `runtime/api/src/pc/PcGateway.kt`；桌面没有 SSH 客户端 | (a) | 0–10 | 主机指纹/远程更新解析 | `SshPcClient.kt:377-391` 又用 `sed` 解析一次 `versionCode` |
| `app` | 861 | `app/desktop-host/src/host/Desktop.kt`、`data/src/storage/JdbcLedger.kt` | 适配 (a)，事务协调 (b) | 30–80 | 只读事务/重试语义 | `AndroidLedger.kt:17-76` vs `JdbcLedger.kt:31-116` |
| `model` | 436 | `plugin/standard/voice/src/model/*`、`data/src/files/media/*` | (a)，重采样 (b) | 20–30 | 采样率/音质 | `AndroidTts.kt:99-126` vs `GptRealtimeSession.kt` 的 `Pcm16Resampler` |
| `cards` | 403 | `plugin/standard/cards/format/src/CardAsset.kt`、`platform/desktop-common/src/cards/DesktopCardPageSlicer.kt` | (b) | 90–140（+93 待确认） | 资产线协议、PNG 解码、默认值差异 | `PhoneCardAssets.kt:15-99` vs `CardAsset.kt:15-201`；`AndroidCardPageSlicer.kt:31-77` vs `DesktopCardPageSlicer.kt:12-67` |
| `memo` | 211 | `plugin/standard/tasks/src/storage/MemoStore.kt`、`MemoReminders.kt` | (a) | 0 | — | `MemoAlarms.kt:31-151` 只用 AlarmManager/NotificationManager，存储已共享 |
| `mika` | 349 | `plugin/device/mika/src/MikaPhoneTools.kt` | 传输 (a)，声明 (b) | 40–60 | 工具声明/`request_id` 漂移 | `MikaPhonePlugin.kt:63-105` 与 `MikaPhoneTools.kt:27-68` 近乎同文；`nameUUIDFromBytes("reduction.mika:"+key)` 两处一致 |
| `settings` | 181 | `plugin/standard/settings/src/LibrarySettings.kt`、`RoleNameMigration.kt` | (a)，迁移 (b) | 20–35 | 旧别名、KeyStore alias | `LegacyAndroidSettings.kt:59-73` vs `DesktopSettingsMigration.kt:114-133` |
| `web` | 278 | `CardExportRoutes.kt`、`CardArchive.kt`、`DesktopHttpResources.kt` | (a)，MIME/头 (b) | 10–25 | Content-Type/安全头 | `HotAssetPathHandler.kt:27-46` vs `DesktopHttpResources.kt:16-32,149-156` |

### 1.2 需要逐条给证据的判断

**平台必需、不要动的部分（确证）。**

- `audio/`：`PcmCapture` 实现共享 `PcmInput`（`runtime/api/src/audio/MicrophoneCapture.kt:6-25`），`PcmPlayer`/`AudioTrackSink` 绑定 `AudioTrack`，`AudioSessionPolicy`/`HeadsetMicController` 处理 `AudioManager` 路由与通话模式。桌面没有等价仲裁逻辑（`plugin/device/desktop-capture/src/SystemAudio.kt:29-132` 只做播放），合并没有收益。
- `pc/`：桌面是 SSH 服务端，Android 是客户端，`PinnedHostKeyRepository`、`SshPcClient` 没有共享实现可并。
- `update/`：`UpdateClient` 的可恢复 HTTPS、`BsPatch`、`UpdateInstaller` 的包管理器/签名/FileProvider 都是 Android 专有。只是 `UpdateManifest` 与 Python 发布端各写一份 schema（`UpdateManifest.kt:19-40`、`release_protocol.py:58-73`），风险是漂移，不是重复可删。
- `memo/`、`voice/wake/`：AlarmManager、前台服务、麦克风生命周期，是平台必需。

**真正的共享代码重复（较可能，可删/并）。**

1. 卡片资产模型：`platform/android/src/cards/PhoneCardAssets.kt:15-99` 与 `plugin/standard/cards/format/src/CardAsset.kt:15-201` 几乎同构（`Kind`/`State`/`CardAsset`/`CardAssetManifest`/`toJson`）。差别是 Android 更宽松：`Kind.parse` 未知值默认 `WORKSPACE_REF`（`PhoneCardAssets.kt:31`），`State.parse` 默认 `STALE`（`:39`），`parse` 忽略 `schema`（`:93-97`）；共享实现会抛错并校验 schema 1（`CardAsset.kt:32-33,41-42,193-199`）。建议让 Android 复用 `CardAsset`/`CardAssetManifest`，只保留手机侧 `present` 重写（`PhoneCardAssets.kt:210-265`）。可删约 70–100 行，风险是要决定“手机遇到未知种类/缺 schema”该宽容还是该失败。
2. 卡片分页切片：`AndroidCardPageSlicer.kt:31-77` 的 zip 遍历、`PAGE_HEIGHT = 1600`、`pageCount` 与 `DesktopCardPageSlicer.kt:12-67` 同一算法，只是 codec 不同（Android `BitmapFactory`，桌面 `ImageIO`）。Android 已抽出 `CardPageCodec`（`:22-29`），可把 `StripCardPageSlicer` 提到共享模块。更关键的是：`AndroidCardPageSlicer` 在 `platform/android/src` 里**没有生产引用**，只有 `platform/android/test/cards/AndroidCardPageSlicerTest.kt:26,48` 构造它；桌面在 `platform/desktop-common/src/DesktopCompanyPlatform.kt:19` 有接线。若产品不打算在手机切片，可整文件删 93 行；若要保留，抽共享可删约 45 行。**证据强，产品意图待查。**
3. Mika 工具声明：`MikaPhonePlugin.kt:63-105` 的四个 `ToolSpec`、参数校验、`request_id` 派生与 `plugin/device/mika/src/MikaPhoneTools.kt:27-68` 近乎逐字相同。端点执行不同（手机连本机 Mika，桌面用官方 CLI），但声明与校验可共享，约 40–60 行。风险是两边描述文案已经开始漂移。
4. 迁移与 KeyStore 小工具：`LegacyAndroidSettings.kt:59-73` 手写角色别名迁移，与 `DesktopSettingsMigration.kt:114-133`、`RoleNameMigration.kt:26-76` 做同一件事；三处 AndroidKeyStore AES/GCM 建 key（`SettingsRepository.kt:41-53`、`CloudPairingSession.kt:47-58`、`AccountWebMessages.kt:76-87`）是同一模板。可抽一个带 alias 参数的 Android helper。合计 20–40 行，收益小但风险低。
5. 内部重复：`PushToTalkSession.transcribe`（`:167`）与 `TurnListener.transcribe`（`:142`）+ `stripEndWord`（`:208`）是两条转写/清理路径；`WavRecorder` 与 `TurnRecorder` 各自累积 PCM/峰值。可并 30–60 行，风险是录音保留与诊断字段必须保持一致。

**生产未接线（待查）。**

- `sync/AccountComputerGateway.kt`（252 行）：`PhoneSync` 构造参数 `accountComputer` 默认为 `null`（`PhoneSync.kt:37`），`AppCore.kt:501` 构造 `PhoneSync` 时没有传它；全仓库只有 `platform/android/test/sync/PhoneAccountPairingTest.kt:113`、`AccountComputerGatewayLifecycleTest.kt:56`、`UnconfiguredPcStartupTest.kt:58` 构造。但 `AccountWebMessages.kt:54-55` 仍读它的 `PREFERENCES`/`OWNER` 常量，所以不能直接当零引用删。要么把账户中继接进 `AppCore`，要么删类并去掉这两个常量引用。**风险高，需产品确认账户中继是否还要。**
- `cards/AndroidCardPageSlicer.kt`（93 行）：同上，只有测试构造。

**不建议动的部分。** `app/AndroidLedger.kt`/`AndroidSqliteDatabase.kt` 与桌面 `JdbcLedger`/`JdbcSqliteDatabase` 看着像重复，但 Android 用 API 35 的 `beginTransactionReadOnly` 和不同重试条件，合并会改变持久化语义；保留适配层。`AndroidBridge` 的 `@JavascriptInterface` 名字/参数必须与共享页面逐个匹配，抽表反而增加反射风险。

**Android 小计：** 低风险可删/并约 **250–400 行**；加待确认的两块约 **595–745 行**；占 15k 的 2–5%。

---

## 二、发布工具（`dev/release`）

本机实测：`dev/release` 顶层**非测试源码 12,981 行**（51 个文件，含 4 个数据文件），`test_*.py` **11,542 行**（34 个文件）。brief 的 12,684 / 11,257 与当前树差约 2%，属提交差异。

### 2.1 每个机制的源码/测试行数与它防的事故

| 机制 | 源码（行） | 测试（行） | 防的事故 | `git log` 是否真拦住过 | 与谁重复 |
| --- | ---: | ---: | --- | --- | --- |
| 冻结源码（`source_archive.py` 385、`source_layout.py` 133、`check_frozen_source.py` 78） | 596 | 530（`test_source_archive` 416 + `test_version_paths` 114） | 发到“移动中的树”、漏平台模块、漏提示词正文、把 runtime 数据/密钥打进包 | **是**：`1ea5e186` 漏平台模块、`2aee43a2` 漏提示词正文、`9ee067d8` 冻结树测试 | 与 `check_frozen_source`、`stages.json` 的 frozen surface 重叠 |
| 内部候选与断点恢复（`internal_build.py` 1008、`build_once.py` 100、`prepare_run.py` 252、`quick_build.py` 487、`lanes.py` 99） | 1,946 | 1,908（`test_internal_build` 1408 + `test_prepare_run` 212 + `test_quick_build` 234 + `test_lanes` 74，含共享） | 恢复旧源码检查点、重复编译、终端断掉丢结果 | **是**：`2f8c8273` 旧源码检查点、`3bb9e1fb` Windows 路径、`55ab8f6a`/`19ba2774` 恢复、`6ac83abc` prepare 恢复 | 内部候选、quick、build_once、windows 回执四套“恢复” |
| 门禁回执复用（`internal_build.py` 的 `gate_fingerprint`/`passed_gate_receipt`、`ci_pipeline.py` 392、`lanes.py`、`run_release_gate.py` 109） | ~590 | ~1,500 | 打包/Windows 失败后重跑 `:verifyRelease`；用别 run 的产物 | 性能/CI：`40b4a516`、`8a42a548`、`eef1392a` | `ship` 的 stage skip、`check` 命令重复同一判断 |
| 渠道准备（`channels.py` 851、`android_transport.py` 722、`android_publish.py` 531） | 2,104 | 2,353（`test_channel_promotion` 1005 + `test_release_downloads` 725 + `test_android_channels` 623） | 版本码跨渠道复用、用未过门禁的包发布、上传中断、Range 被忽略 | **是**：`55e9cd91`、`0dda1108`、`cce65d99`、`a1aa1020` | `release.sh` 内联版本码检查；`android_transport` 与 `publish_files` 两套上传 |
| 封存（`bundle_windows_cards.py` 874、`make_update.py` 184） | 1,058 | 586 + 203（`test_windows_build`、`test_renderer_cache`） | 封存字节来自不同构建；缺 WebView2/Git/shell；补丁不能还原新包 | **是**：`36ea9223`、`46e7de4e`、`711f4b3d` | `windows_candidate`、`windows_checks` 也查同一身份 |
| 本机安装（`install_internal_timer.py` 58 + PS1 12、`release.sh` install 段） | ~125 | ~130（`test_install_internal_timer` + `test_release_entry` 部分） | 装错 ZIP/版本码；后端没起来也报成功 | **是**：`182c2f1e`、`3f486b9e` | `channels.require_unused_version_code` 与 `release.sh:448-454` 重复 |
| 无浏览器安装包检查（`installed_http_check.py` 142） | 142 | 在 `test_internal_build` 内 | 包能启动但资源与构建树不一致；只靠浏览器看不出 | **是**：`f1c37251` | 与手工浏览器旅程、`verify_frontend_report` 覆盖不同观察，**不要当重复删** |
| 公网发布与回读（`publish_files.py` 516、`public_routes.py` 307、`public_projection.py` 109、`public_migration.py` 417、`legacy_routes.py` 93、`publish-routes.py` 178） | 1,620 | 2,200+（`test_publish_files` 515 + `test_release_boundary` 573 + `test_public_migration` 416 + `test_public_assets` 273 + `test_publish_contract` 269 + `test_legacy_routes` 74） | 清单先切、字节不可读；覆盖不可变名；迁移旧下载；改历史 sidecar | **是**：`cce65d99`、`55e9cd91`、`a1aa1020` | `android_transport` 路由发布与 `publish_files` 文件发布**两套完整实现** |
| 回滚/状态保留（`state_retention.py` 399、`release_state.py` 39） | 438 | 368 | 删掉仍被 live/seal 引用的状态；跟随符号链接；发布中删状态 | **是**：`3f486b9e`（预演发现 90 路径/19 GB） | 与 seal/latest 的保护重叠 |
| Windows 检查（`windows_checks.py` 467、`windows_candidate.py` 268、`verify_windows_receipts.py` 74、PS1 383） | 1,192 | 1,060（`test_windows_checks` 268 + `test_windows_candidate` 441 + `test_windows_receipts` 93 + `test_windows_build` 586 共享） | 不同包的 Package/Interactive 回执拼接；保留包身份不符；并发验收 | **是**：`0caaf151`、`3bb9e1fb`、`629212aa`、`2821549b` | `windows_checks`/`windows_candidate`/`verify_windows_receipts`/`ci_pipeline` 四层查同一身份 |
| CI 输入（`ci_pipeline.py` 392） | 392 | 524 | 消费别 run 的 source/desktop/APK/ZIP | **是**：`8a42a548`、`eef1392a` | 与 `verify_compiled_inputs`、`windows_candidate`、`verify_windows_receipts` 重叠 |
| 环境契约（`requirements.py` 208 + `.env` 23、`preflight.py` 291） | 522 | 225 | 证书过期、PS1 解析失败、超长路径、generated 过期 | **是**：`fd82f5a9`、`46e7de4e`、`3acac02d`、`18474a13` | `preflight` 与 `package_inputs` 都查 import |
| 格式/版本/清单（`formats.py` 97、`release_protocol.py` 306） | 403 | 372 | Beta 写出 Stable 读不了的东西；清单/资产不合法 | **是**：`0dda1108`、`55e9cd91` | `channels` beta guard、`public_routes` 路径检查 |
| 计时/基准/依赖/打包输入（`release_timing.py` 377、`release_benchmark.py` 98、`dependency_preparation.py` 446、`package_inputs.py` 170、`webview2-sdk.ps1` 76） | 1,167 | 545 | 基准假通过、`node_modules` 不匹配、WebView2 腐烂 | 性能/CI 特性，非事故 | `preflight`/`package_inputs`/`build-windows-shell` 重叠 |
| 阶段清单（`stages.py` 232 + `stages.json` 69） | 301 | 167 | 阶段只在文档里有、执行入口缺失 | **是**：`166e8c53` | 取代了原来手写的多份列表 |

### 2.2 这两天两次真实事故说明哪里过度复杂

**事故一：恢复了旧源码的检查点（`2f8c8273`）。** 中断的内部构建留下 `internal/.frozen-*` 检查点，恢复时只校验内部完整性（`stage.json`/`inputs.json`/`source.tar` 存在、候选与归档 sha 一致），没有和当前工作树比。于是编辑代码后仍会继续旧检查点，用旧源码去验证/封存。修复是在 `recoverable_checkpoint()` 里加 `source_id(live_inputs) == stage["candidate"]`（`internal_build.py:560-576`），不一致就放弃并重新冻结（`:617-635`）。

这说明：同一套流程里有 `internal/.frozen-*`、`internal/.resume-*`、`internal/.work`、`internal/latest.json` + `last-failure.json`、`build-runs/<candidate>` 五处状态；检查点键刻意不含源码身份，修复只能再补一层身份比较。这是“恢复机制太多”的直接成本，而不是缺少保护。

**事故二：归档规则漏掉 `runtime/` 命名空间下的提示词正文（`2aee43a2`）。** 提示词目录在 `runtime/api/resources/prompts/catalog/`，其中有些文件名本身以 `runtime/...` 开头（如 `runtime/tool/failure/prefix.txt`）。`source_archive.selected()` 只剥掉最外层 `runtime/`，剩下的内层 `runtime` 段命中黑名单 `SKIP_DIRS`（`source_archive.py:89-92`），正文被丢掉，冻结树里 `ModelText` 类初始化直接失败。修复是给 `runtime/api/resources/prompts/catalog/` 的 `.txt`/`.json` 提前白名单返回（`:115-119`），并加一条枚举全部 catalog 条目的回归（`test_source_archive.py:336-346`）。

这说明：归档规则是“先列根目录/前缀，再用目录名黑名单排除”的例外链（`source_archive.py:125-163` + 手维护 `ROOT_FILES`），合法源码目录 `runtime` 和运行时数据目录同名就撞车。这和 `1ea5e186`（漏平台模块）是同一类故障：应该是正向允许清单，而不是不断补例外。

### 2.3 最小可用发布流程轮廓

保留（约 4,800–5,500 行源码）：

| 保留 | 证据 | 行数 |
| --- | --- | ---: |
| `doctor` + `preflight`（签名、PS1 解析、路径预算、generated、import） | `release.sh:287-314`、`preflight.py:97-258` | 291 |
| 正向白名单源码冻结 + 布局 + 身份 | `source_archive.py:106-354`、`source_layout.py:106-132` | 518 |
| 单一内部构建：源码键检查点、门禁、验证、封存 | `internal_build.py:74-76,560-576,695-968` | ~600 |
| 门禁回执复用 | `internal_build.py:228-284,796-817` | ~90 |
| 桌面包复用 | `build_once.py:37-100` | 100 |
| 渠道准备 + Android 发布 | `channels.py:395-589`、`android_publish.py:208-297` | ~400 |
| 单一文件发布器（不可变上传 + CAS + 回读 + 回滚） | `publish_files.py:189-447` | ~260 |
| 发布协议 + 投影 | `release_protocol.py:32-221`、`public_projection.py:18-109` | 415 |
| Windows 候选/检查/回执 + PS1 | `windows_candidate.py`、`windows_checks.py`、`verify_windows_receipts.py`、`build-windows-*.ps1` | ~1,190 |
| 无浏览器安装包检查 | `installed_http_check.py:45-142` | 142 |
| 格式兼容 + 补丁 | `formats.py:33-97`、`make_update.py:88-180` | 281 |
| 状态保留 + 原子写 | `state_retention.py:185-379`、`release_state.py:8-39` | 438 |
| 阶段清单（精简校验） | `stages.py`、`stages.json` | ~170 |
| `release.sh`（去掉重复分支） | `release.sh` | ~400 |

删掉（约 8,000 行源码 + 7,500 行测试）：

- `quick_build.py` 487 / `lanes.py` 99 + 308 测试：只做本地快车，产物 `gate: not-run`，不是发布门禁。
- `ci_pipeline.py` 392 / 524：单机发布用不到；它绑定的是跨 job 产物。
- `android_transport` 的路由发布半段（约 230）+ `public_routes.py` 307 + `publish-routes.py` 178 + `public_migration.py` 417 + `legacy_routes.py` 93 + 1,332 测试：历史 Caddy 路由与一次性迁移；文件发布已覆盖。
- `release_timing.py` 377 + `release_benchmark.py` 98 + 292 测试：性能证据，不阻塞正确性。
- `dependency_preparation.py` 446 / 170：用普通 `npm ci` + lockfile 取代。
- `package_inputs.py` 170 / 74：并入 `preflight`。
- `webview2-sdk.ps1` 76：`build-windows-shell.ps1` 已校验 pin。
- `prepare_run.py` 252 / 212：后台监督并入 `release.sh`。
- `install_internal_timer.py` 58 + `install-internal-trigger.ps1` 12 + `watch-internal.sh` 12：夜间自动构建。
- `update-server/server.py` 33：本地 HTTPS 开发代理。
- `channels.publish_sealed` 中非 `files` 分支（约 56）：只留文件发布。

丢失的保护：历史 Caddy 路由/旧宽下载迁移、CI 跨 job 回执、本地快车、计时/基准回归、可篡改的 `node_modules` 防护、后台 prepare 监督、夜间自动构建。保留的保护：旧源码不能封存、未验证字节不能上公网、版本码不跨渠道撞、清单只在字节校验后切换、回滚能恢复上一份清单、安装包经 HTTP 证明、Beta 不能写 Stable 读不了的格式。

**发布小计：** 源码 12,981 → 约 5,000（**−8,000**）；测试 11,542 → 约 3,500（**−8,000**）。合计 **−16,000 行**，约 −62%。这是本报告里依据最强的一块（多数删除项都有“重复实现”的直接证据）。

---

## 三、测试与检查

### 3.1 按目录的行数

| 目录 | 行数 | 说明 |
| --- | ---: | --- |
| 各模块就近测试（`app/platform/runtime/data/logging/plugin` 的 `test/`） | 32,849 | 其中 `platform/android/test` 8,411、`app/desktop-superagent-host/test` 3,969、`plugin/standard/cards/{format,tools}/test` 3,128、`data/test` 2,641 |
| `dev/checks/integration` | 39,347 | `superagent-runtime` 12,440、`desktop-windows` 9,021、`application` 8,768、`desktop-superagent` 3,837 |
| `dev/checks/platform` | 26,423 | 主要是 `android` 与 `windows` |
| `dev/checks/plugin` | 14,070 | 源码；含约 11.9k 行 PNG 基线 |
| `dev/checks/support` | 4,605 | 隔离夹具、模型、浏览器、桌面 |
| `dev/release/test_*.py` | 11,542 | 见第二节 |
| `dev/checks/dev` / `data` / `docs` / `logging` | 933 / 382 / 352 / 81 | 小 |
| 其他（`tests/`、Go 测试） | ~1,790 | |
| **合计** | **约 132,374** | 与 brief 的 132,385 基本一致 |

夹具单独看：`policy-conformance.json` 79,397 行、`upstream-conformance.json` 35,226 行、`management-reference.json` 5,603 行，合计约 **120k 行**，都由生成脚本产出（`policy-conformance.mjs`、`management-reference.mjs`）。这些不是“测试逻辑”，但按行数算，是总量最大的单一来源。（后续：前两份及 `policy-conformance.mjs` 已随上游一致性基准删除，`management-reference.json` 仍在。）

### 3.2 五类可疑测试

**A. 只测已删除/将删除代码的测试：0 行有效。** 第一批删除已在 `f5826bf1` 连同测试一起完成（437 行测试删除、10 行新增）。`CapabilityId`、`CardPatch`、`AppearancePreferences`、`GitHubTool`、`DeviceBattery`、`LocalShell`、`ReductionDevelopmentTool`、`WorkerSkillCatalog`、`AskUserTool`、`WorkspaceBuiltinTools`、`HistorySync`、`RecordedDiagnostics`、`ModelTransport` 别名在活动测试里都没有引用；`archive/` 还有引用但不在构建里。注意 `BetaHarnessToolsTest.kt:118-119` 和 `TicketGrantTest.kt` 用的是仍在用的字符串式 `permitsCapability(name)`，**不要误删**；`dev/checks/integration/application/.../LocalShell.kt` 是测试替身，不是被删的生产类。

**B. 同一行为多层重复断言（较可能，约 1,300–2,200 行可并）。**

| 行为 | 文件 | 估计可并 |
| --- | --- | ---: |
| 工具声明快照 | `CapabilityDeclarationSnapshotTest.kt`（77）与 `WorkspaceCapabilityDeclarationSnapshotTest.kt`（31）重复断言 `read`/`shell`/`organize_cards` | 31 |
| 聊天天流恢复状态机 | `chat-stream-recovery.cjs`（422）、`chat-stream-recovery.test.mjs`（268）、`desktop-chat-stream.test.mjs`（109）同一 CR01–CR10 | 350–500 |
| 卡片修订/表格/附件 | `CardRepositoryTest.kt`（258）、`CardTransactionTest.kt`（29）、`CardWriteContractTest.kt`（82）、`CardComponentOperationsContract.kt`（483）、`TableOperationIdTest.kt`（17）、`AttachmentDeleteTest.kt`（123） | 300–500 |
| Windows 包/套件/回执 | `test_stage_manifest.py`（167）、`test_windows_checks.py`（268）、`test_windows_receipts.py`（93）、`test_windows_candidate.py`（441）、`test_ci_pipeline.py`（524 部分） | 400–700 |
| 阶段顺序/入口一致 | `test_release_entry.py`（876）里 `test_ship_...` 与 `test_release_...` 近乎同文；`test_stage_manifest.py`（167）再导出一遍顺序 | 200–400 |
| 文章渲染工具 | 插件 `RenderArticleToolTest.kt`（27）与 integration 同名（239）；`42b8d54f` 已删过一轮 | 20–40 |

**C. 断言措辞/实现细节而非行为（20 文件 / 3,089 行，建议改写约 300–500 行）。** 典型：`DataDirectoryLockTest.kt:26` 中文锁文案、`RelayStatusTest.kt:180,193` 精确 stderr、`PhoneWorkspaceReadToolTest.kt:77,142,150` 中文授权句、`CapabilityDeclarationSnapshotTest.kt:52` 硬编码 SHA-256、`CapabilityDispatcherTest.kt:171-172` 长结果页文案、`ModelLoopTest.kt:151,185` 精确纠正句。错误码（`permission`/`invalid_arguments`/`unknown_tool`/`timeout`）是行为，应保留；精确人话句子改成共享 `ModelText` 常量或只断言语义。

**D. 永远不可能失败/低信号（约 500–800 行可删/并）。** 没找到 `assertTrue(true)`、`@Ignore` 或空 `@Test`。真实问题是“只测声明”的模板：`ZhihuPluginTest.kt`（66）、`WeChatPluginTest.kt`（66）、`EmailPluginTest.kt`（66）几乎同一模板，可参数化；`TailscalePluginTest.kt`（82）、`WorkspaceReadDeclarationTest.kt`（26）、`SuperAgentHealthTest.kt`（24）。另有 3 处过宽异常断言：`ChatMessageTest.kt:50-53` 吞任意异常、`LongAudioAsrTest.kt:61` 只 `isFailure`、`PhoneAssistantToolShapeTest.kt:82` 只 `isFailure`——应加强而不是删。环境门控测试（`assumeTrue`，约 1,236 行）应按 AGENTS.md 记 `not-run`，不要当失败删掉。

**E. 为已不存在/旧版本做兼容（约 1,000–1,500 行可退役）。** `CapabilityPackagesPreviousReleaseTest.kt`（27）、`CardSourcesPreviousReleaseTest.kt`（20）、`PreviousReleaseConfigStartupTest.kt`（88，启动 1.0.159 配置）、`test_legacy_routes.py`（74）、`test_public_migration.py`（416，需旧公网主机不再用了才可删）。**保留**：`LegacySessionMigrationTest.kt`（120）、`LegacyFrozenTicketTest.kt`（91）、`RoleNameMigrationTest.kt`（133）、`DesktopSettingsMigrationContract.kt`（134），只要升级窗口还覆盖那些版本。

### 3.3 这两天真实拦住过缺陷、必须保留的测试

| 缺陷 | 必须保留的测试 | 文件 |
| --- | --- | --- |
| Beta 轮次卡 35 分钟、standing 回复丢失 | `aSilentMasterFailsWithinTheBound...`、`aResultQueuedDuringAFlushIsStillDelivered`、`aTurnNeverWaitsPastTheRunDeadline` | `BetaConversationEngineTest.kt`、`BetaDispatchIntegrationTest.kt`、`TurnTimeoutsTest.kt` |
| 无效模型输出没有原因原文 | `keepsTheKindAndMessageOfAnInvalidModelOutput`、`truncatesALongMessageAndNamesTheLatestReason` | `DiagnosticDigestTest.kt`、`ModelLoopTest.kt` |
| `todo` 从未实例化 | `aWorkerCallToTodoReachesTheWrappedTool`、`aWorkerAddWritesTheSharedStore...` | `BetaHarnessToolsTest.kt`、`BetaMemoToolTest.kt` |
| 用户移不动正式提示词卡 | `theUserMovesAFormalPromptCard`、`anAgentCannotMoveAFormalPromptCard` | `PromptCardAccessTest.kt` |
| 能力分发/声明漂移 | 声明快照 + `unknown_tool`/`invalid_arguments`/`permission`/`timeout` | `CapabilityDispatcherTest.kt`、`CapabilityDeclarationSnapshotTest.kt` |
| 会话状态分裂 | 迁移 + append-only 顺序 | `LegacySessionMigrationTest.kt`、`SessionStoreTest.kt` |
| 上传中断不恢复 | resume-from-staged-prefix | `dev/release/test_publish_files.py` |
| 1.0.182 暂存目录重叠 | `betaHarnessWithABroadAuthorizedProfile...`、`StagingReachabilityTest.*` | `WorkspaceShellInputsMountsTest.kt`、`test_workspace_paths.py` |
| Windows relay 半关闭丢写 | half-close interop | `windows-interop.test.cjs` |
| 提示词正文漏冻结 | `test_every_prompt_catalog_body_is_frozen` | `test_source_archive.py:336-346` |
| 旧源码检查点 | `test_internal_build.py:1027-1089` | `test_internal_build.py` |

### 3.4 删减后的估计与仍覆盖的行为

- **安全档**：−4,500 行（3.4%），删 D 的声明模板、E 的 v1 样本、C 的措辞细节，保留全部缺陷测试。目标约 127,900。
- **中等档**：再合并 B 的重复层、压缩 UI/integration/release 重叠，−10,000 到 −14,000 行（8–11%），目标约 114,000–118,000。
- **激进档**：再退役升级窗口外的迁移测试并重建 golden，再 −8,000 到 −12,000 行源码；夹具另算。
- 仍覆盖：发布门禁/封存/恢复、模型流与无效输出证据、Beta 有界轮次与 standing 回复、工具能力分发与声明、卡片创建/读写/移动/删除/修订/表格/附件、提示词用户与 agent 边界、存储迁移与 append-only、同步幂等、配对/控制重试、Android 音频/更新、Windows supervisor/relay、UI 聊天天流恢复。

---

## 四、汇总

| 区域 | 现有（行，实测） | 可删（行，估计） | 依据强度 | 风险 | 建议顺序 |
| --- | ---: | ---: | --- | --- | --- |
| Android 共享重复 | ~350–600 | 250–400 | 较可能 | 中：资产默认值、分片 codec、Mika 声明漂移 | 3 |
| Android 未接线块 | 345 | 0–345 | 待查（需产品定账户中继/手机切片是否保留） | 高 | 4 |
| 发布工具源码 | 12,981 | 8,000（→约 5,000） | 确证（多套恢复/发布重复） | 中：丢历史路由/CI/快车/计时的保护 | 1 |
| 发布工具测试 | 11,542 | 8,000（→约 3,500） | 确证 | 中：随删机制一起删 | 1 |
| 测试/检查 | 132,374 | 4,500（安全）–14,000（中等） | 较可能 | 中：别删掉真实拦住缺陷的用例 | 2 |
| golden 夹具（另计） | ~120,226 | 可达 ~95,000（按需生成/压缩） | 待查 | 中高：需重建生成器与基线 | 5 |

**顺序建议：** ① 先砍发布工具的多套恢复/双发布器（收益最大、证据最强，且本任务只审不改，留给后续批次）；② 再合并测试重复层并退役 v1/迁移样本；③ 然后处理 Android 卡片资产/切片/Mika 声明；④ 最后再决定账户中继和手机切片；⑤ 若确实要 −30% 以上，再评估 golden 夹具的按需生成。

### 整个仓库现实可达多少，离 30–50% 差多少

用 brief 的口径（产品 110,321 + 测试与检查 132,385 + 构建与发布 19,110 ≈ **261,816 行**）为基线：

- 只做“删重复实现 + 精简代码”：发布约 −16,000、测试约 −10,000 到 −14,000、Android 约 −700，**合计约 −27,000 到 −31,000 行，约 −10% 到 −12%**。
- 再把产品里审计报告点名的重复装配/旧链路算上（本任务范围外，估计再 −8,000 到 −15,000），**约 −35,000 到 −46,000 行，约 −13% 到 −18%**。
- 要到 **−30%（约 −78,500）**，必须额外处理约 **120k 行 golden 夹具**（例如全部改为生成/压缩后按需读取，可算 −95k）或退役 CI、历史迁移、旧发布路由。也就是说，**差的不是产品代码，而是测试夹具和历史流程**。

数字说明：发布工具、测试目录、`dev/release/test_*.py` 的行数是本机 `wc -l` 实测；产品 110,321、测试 132,385、构建发布 19,110 直接采用 brief 口径（与本机实测存在 2–5% 分支差异）。可删行数是保守区间，标“确证”的以重复实现或真实事故为据，标“较可能/待查”的需要产品确认或后续实测。

---

## 验证

- 本报告为只读审计，未改任何产品、测试或发布代码。
- 写完报告后运行 `npm run test:layout --prefix dev/checks`，确认报告位置、链接与角色名检查通过；结果见提交说明。
