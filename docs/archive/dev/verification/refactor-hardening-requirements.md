# 重构收口与模块化强制验收要求

> 快照时间：2026-12-02  
> 工作树：`C:\Users\mindtravel\source\rd-module-cleanup`  
> 分支：`refactor/module-ownership`  
> WSL 路径：`/mnt/c/Users/mindtravel/source/rd-module-cleanup`  
> 上游行为参考：`/tmp/opencode/dsh-superagent-prototype`，commit `8c32a9d`

本文是强制整改要求，不是建议，不是讨论稿，也不是“后续可优化”的清单。

执行者必须直接修改代码、调整模块、迁移或补充测试、运行验证并提交证据。  
禁止只给计划，禁止把未完成项包装成下一阶段，禁止用“测试全绿”掩盖架构债务。

**现有测试是否保留、迁移、重写、删除，以及需要补充哪些测试，由执行者自行决定。**  
本文只定义风险、边界和验收条件，不规定具体测试用例。执行者不得反问“测试应该写哪些”。

## 1. 当前真实状态

旧的 `45/45` 结论已经过时。

最新 `r8-full` 日志为：

```text
Tests run: 45, Failures: 7
```

日志位置：

```text
D:\Reduction-review\native-repair-1202-033422\r8-full\junit.log
```

失败中包含：

```text
ClassNotFoundException:
  com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
  com.mindtravel.reduction.desktop.PenAnnotations$Rejected
  com.mindtravel.reduction.desktop.ToolPlugins
  com.mindtravel.reduction.desktop.WorkspaceStartup
```

同时发现一个新的严重问题：

```text
app/desktop-host/src/...  存在源码
app/desktop-host/build.gradle.kts  不存在
```

`app/desktop-host` 当前不会被 Gradle 注册为模块，也不会进入 `installDist`。  
其中的 `ChiefOffice.kt`、`SuperAgentChildren.kt`、`SuperAgentWorkspaceHost.kt` 等文件还存在与旧模块重复或未接线的风险。

这不是测试问题，这是模块未接线和源码所有权错误。  
在解决前，禁止声称项目可编译、可打包、可测试通过。

## 2. 当前债务

### 2.1 `app/desktop-host` 是孤儿模块

必须二选一：

- 正式新增 `app/desktop-host/build.gradle.kts`，接入构建、测试、依赖和分发包；
- 或者删除该目录，并把仍需要的源码归回正确 owner。

禁止保留“目录里有源码，但 Gradle 不编译”的状态。

必须检查并处理重复：

- `app/desktop-host/src/host/ChiefOffice.kt`
- `plugin/harness/legacy/host/src/chief/ChiefOffice.kt`
- `app/desktop-host/src/superagent/SuperAgentWorkspaceHost.kt`
- `plugin/harness/superagent/host/src/SuperAgentWorkspaceHost.kt`

重复源码不得通过不同 classpath 共存。

### 2.2 `platform/desktop-common` 仍是应用装配层

当前仍直接依赖：

- `app:assembly`
- `app:superagent`
- `plugin:standard:*`
- `plugin:harness:*`

必须拆分：

- `platform/desktop-common` 只保留平台契约和平台无关 host 服务；
- 应用装配移到独立 host/application 模块；
- common 不得继续承担完整应用装配；
- 不得用大面积 `api` 把 feature 依赖透传给所有平台。

### 2.3 测试 owner 仍未收口

当前大致分布：

- `platform/desktop-common/test`：4
- `platform/windows/test`：70
- `tests/platform/windows`：9
- `platform/wsl/test`：1
- `runtime/chat/test`：3
- `plugin/tool/workspace/test`：1
- `tests/plugin/tool/workspace`：7

测试是否保留、迁移、拆分、合并、删除、补充，由执行者自行决定。  
但必须按生产 owner 组织，且不能降低风险覆盖。

### 2.4 手机侧仍有平台路径硬编码

`platform/android/src/sync/PhoneWorkspaceControl.kt` 仍在构造命令字符串时写死：

```text
powershell.exe
```

端口已改为 `PhoneBackendEndpoint.configured`，这部分方向正确。  
但 PowerShell 启动方式仍应变成明确配置或平台能力，不应作为不可替换字符串散落在同步协议里。

### 2.5 测试隔离仍有噪声

历史日志中仍有：

```text
OverlappingFileLockException
```

必须确保测试使用独立数据库、目录、端口、配置文件和浏览器上下文。

## 3. 已收口项，不要重复报告

以下项目已经在当前代码中改善，不再作为旧债务重复列出：

- `runtime/chat` 已不再依赖 plugin/app/platform。
- `runtime/chat` 的源码路径已从 `src/app` 调整为 `src/chat`、`src/model/chat`。
- `ChatSession` 的 `Application assembly only` 旧注释已移除。
- `plugin/tool/workspace` 已改为依赖 `runtime:workspace`，不再直接依赖 `plugin:standard:settings` 和 `plugin:standard:cards:tools`。
- `plugin/harness/legacy/host` 已改为依赖 `runtime:workspace`，不再直接依赖 `plugin:tool:workspace`、`plugin:tool:calculator`、`plugin:tool:search`。
- `app/superagent` 不再通过 `plugin:tool:workspace` 暴露工具实现。
- `PhoneSync` 和 `AccountComputerGateway` 中旧的 `8780` 直写已明显减少。
- 设置默认值已集中到 `desktop-defaults.json` / `DesktopDefaults`。

如果后续回退这些改动，必须被视为新 regression。

## 4. 强制依赖规则

禁止：

```text
runtime -> plugin
runtime -> app
runtime -> platform

plugin/tool -> plugin/standard
plugin/tool -> plugin/harness
plugin/tool -> app

plugin/harness -> plugin/standard
plugin/harness -> plugin/tool
plugin/harness -> app
plugin/harness -> platform

plugin/standard -> plugin/harness
plugin/standard -> platform
plugin/standard -> app

platform/windows <-> platform/wsl
platform -> app 内部实现
```

`platform/desktop-common` 不得承担完整应用装配。

不允许“暂时保留”“白名单例外”“后续再拆”。

## 5. 强制构建规则

- 默认使用 `implementation`
- `api` 只允许导出真正的公开契约
- 禁止用 `api` 让下游编译
- 禁止用 `testImplementation` 隐藏生产依赖
- 禁止用 `compileOnly` 规避运行时依赖
- 禁止反射加载实现
- 禁止同包名伪装
- 禁止兼容软链接
- 禁止复制源码到 common
- 禁止新增多套源码根
- 每个生产包只能属于一个声明模块
- 每个测试目录只能映射一个生产 owner
- 禁止重复 class、重复资源、重复 `META-INF/services`
- ServiceLoader 不允许静默 fallback
- 目录中存在源码但未被 Gradle 注册，视为构建失败

## 6. 强制设置规则

默认值只允许来自：

- `desktop-defaults.json`
- `AppSettings`
- `SettingsGateway`
- 明确的 platform capability

生产代码禁止硬编码：

- 端口
- host
- endpoint
- Git 路径
- Python 路径
- PowerShell 路径
- browser 路径
- 用户目录
- workspace 默认值
- 任何安装路径

手机侧必须使用 profile/settings。  
桌面侧必须使用集中配置。  
测试临时路径不得进入生产默认值。

## 7. 测试保持与补充责任

测试内容由执行者自行决定，包括：

- 保留哪些现有测试
- 迁移哪些测试
- 重写哪些测试
- 删除哪些测试
- 补充哪些测试

执行者必须提交测试方案，并解释：

- 每个测试覆盖什么风险
- 哪些风险没有自动化覆盖
- 为什么这样分层
- 测试如何隔离数据库、目录、端口和浏览器上下文
- 为什么删除或迁移旧测试不会降低风险覆盖

本文件只定义风险范围，不规定具体测试用例。

执行者必须自行覆盖至少以下风险：

- SuperAgent core/replay 行为和上游一致性
- TaskHarness、设置注入、手机控制、停止/重试/恢复
- SQLite 事务、receipt 幂等、summary/report/history 一致性
- 重启、重送、失败回滚、旧记录迁移
- UI 的 loading、empty、streaming、delivery-pending、history-restored、error、stopped
- 提交、流式回复、重连、重送、停止、刷新恢复
- 模块禁止边、硬编码、测试 owner、重复资源/服务

禁止：

- 为通过代码而削弱测试断言
- 删除失败测试但没有替代覆盖说明
- 用跳过测试代替修复
- 只依赖 Windows 原生测试覆盖 common/WSL 行为
- 测试依赖固定端口、固定用户目录、固定安装路径
- 共享可写数据库或目录

## 8. 验证要求

所有修改完成后执行一次完整验证，不要用反复全量运行掩盖问题。

### WSL 编译

```bash
export JAVA_HOME=/home/mindtravel/tools/jdk-17.0.2
./gradlew --offline \
  :platform:windows:compileTestKotlin \
  :platform:windows:installDist
```

### 机器检查

执行一次模块边界、硬编码、测试 owner、重复资源和服务检查。  
检查必须能失败构建，不允许白名单绕过。

### Windows 原生

执行一次全量，结果必须为：

```text
Tests run: 0, Failures: 0
```

失败后只重跑失败目标，不准反复全量刷结果。

日志中不得出现 `OverlappingFileLockException`。

## 9. 交付物

必须提交：

- 实际代码修改
- 修改后的模块依赖图
- 自行设计的测试方案
- 测试保留/迁移/删除/新增清单及理由
- `app/desktop-host` 的接线或删除说明
- 一次 WSL 编译日志
- 一次机器检查日志
- 一次 Windows 原生全量日志
- 仍未解决的阻塞点及原因

## 10. 不合格条件

以下任一出现，直接判定失败：

- `app/desktop-host` 仍有源码但未注册构建
- 仍有重复 `ChiefOffice` / `SuperAgentWorkspaceHost` 源码
- 仍有 `runtime -> plugin/app/platform`
- 仍有 `plugin/tool -> standard/harness`
- 仍有 `plugin/harness -> standard/tool`
- `platform/desktop-common` 仍承担完整应用装配
- 手机侧仍硬编码端口或 PowerShell 路径
- 生产代码重新出现设置硬编码
- 测试断言被削弱
- 删除测试但没有替代覆盖说明
- 测试 owner 未迁移
- 用 `api` / `testImplementation` / `compileOnly` 隐藏依赖
- 用反射、同包名、软链接绕过边界
- 没有测试方案就声称完成
- 没有日志就声称完成
- 只给计划不修改代码

## 11. 最终判定

目标不是“测试通过”，而是：

- 所有源码都有模块 owner
- 所有模块都能被 Gradle 注册
- 模块边界可机器验证
- 设置传递可追踪
- 硬编码不再扩散
- 测试分层合理
- 测试由执行者自主设计并能解释
- 失败可定位
- 工程规范不依赖人工记忆维持

测试全绿只是最低条件。  
任何用测试变绿掩盖架构债务、孤儿模块、重复源码或设置债务的行为，均视为不合格。
