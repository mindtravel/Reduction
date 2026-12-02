# 重构收口、发版优先级与测试严谨性

> 快照时间：2026-12-02  
> 工作树：`C:\Users\mindtravel\source\rd-module-cleanup`  
> 分支：`refactor/module-ownership`  
> 上游行为参考：`/tmp/opencode/dsh-superagent-prototype`，commit `8c32a9d`

## 一、结论先行

当前优先级不是减行，而是：

1. 完成重构和模块接线；
2. 恢复稳定构建；
3. 发版；
4. 发版后跑完整回归、分发包和安装验证；
5. 发布验证通过后，再处理减行。

减行不是发版前置条件。  
“跑通、能发、发版后测试通过”优先于“行数下降”。

禁止为了减行提前删除仍承担行为、兼容或迁移责任的代码。  
禁止把“模块数减少”或“目录改名”当成重构完成。

## 二、当前代码事实

以下结论来自当前工作树，不来自旧日志或旧总结。

### 2.1 最新测试状态不是 45/45

最新 `r8-full` 结果是：

```text
Tests run: 45, Failures: 7
```

日志：

```text
D:\Reduction-review\native-repair-1202-033422\r8-full\junit.log
```

失败包含 `ClassNotFoundException`：

```text
com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
com.mindtravel.reduction.desktop.ToolPlugins
com.mindtravel.reduction.desktop.WorkspaceStartup
com.mindtravel.reduction.desktop.PenAnnotations$Rejected
```

旧的 `r6-full` 45/45 已被当前工作树推翻。  
继续引用旧结果属于误报。

### 2.2 `app/desktop-host` 是孤儿模块

当前存在：

```text
app/desktop-host/src/...
app/desktop-host/build.gradle.kts 不存在
```

Gradle 不会注册该目录，`installDist` 不会包含其中的类。  
同时存在重复源码：

```text
app/desktop-host/src/host/ChiefOffice.kt
plugin/harness/legacy/host/src/chief/ChiefOffice.kt

app/desktop-host/src/superagent/SuperAgentWorkspaceHost.kt
plugin/harness/superagent/host/src/SuperAgentWorkspaceHost.kt
```

这不是简单的目录问题，而是源码 ownership 失效。

### 2.3 已收口的依赖不能回退

当前代码中以下方向已经改善：

- `runtime/chat` 不再依赖 plugin/app/platform。
- `runtime/chat` 源码已从 `src/app` 调整为 `src/chat`、`src/model/chat`。
- `plugin/tool/workspace` 依赖 `runtime:workspace`，不再直接依赖 standard settings/cards。
- `plugin/harness/legacy/host` 依赖 `runtime:workspace`，不再直接依赖具体 tool。
- `app/superagent` 不再暴露 `plugin:tool:workspace`。
- 手机端大部分 `8780` 直写已改为 `PhoneBackendEndpoint.configured`。
- 默认值已集中到 `desktop-defaults.json` / `DesktopDefaults`。

这些改动如果回退，视为 regression。

### 2.4 `platform/desktop-common` 仍是装配层

它仍直接依赖：

```text
app:assembly
app:superagent
plugin:standard:*
plugin:harness:*
```

它不是一个干净的平台公共层，而是完整应用装配层。  
这会导致平台模块间接依赖所有 feature，边界无法真正验证。

### 2.5 手机侧仍有平台路径硬编码

`platform/android/src/sync/PhoneWorkspaceControl.kt` 仍直接拼接：

```text
powershell.exe
```

端口已经走配置，但执行器路径仍散落在同步协议字符串里。

### 2.6 测试 owner 仍然错位

当前大致分布：

```text
platform/desktop-common/test   4
platform/windows/test          70
tests/platform/windows          9
platform/wsl/test               1
runtime/chat/test               3
plugin/tool/workspace/test      1
tests/plugin/tool/workspace     7
```

`platform/windows` 仍然承担大量 common/host 行为测试。  
测试失败时无法快速判断是平台问题、common 问题还是打包问题。

### 2.7 行数仍在增长

按统一口径统计生产代码：

```text
当前约 125,406 行
共同基线约 91,659 行
净增约 33,747 行
```

这个数字包含：

- 分支已有功能
- 新增平台适配层
- 新增配置和诊断
- 搬迁代码
- 测试夹具和发布脚本

因此它不能直接证明重构失败，也不能证明重构没有减行。  
但它足以说明：现在不是减行阶段。

## 三、当前必须先做的事

### 3.1 修复构建图

- 处理 `app/desktop-host`：要么新增 `build.gradle.kts` 并接入依赖、测试、分发包，要么删除目录并把源码归回唯一 owner。
- 删除重复的 `ChiefOffice`、`SuperAgentWorkspaceHost`。
- 删除旧空壳模块目录、旧源码根和兼容软链接。
- 确保每个生产目录、每个测试目录都有唯一 Gradle owner。

### 3.2 恢复同源测试

- 测试 classpath 必须由 Gradle 生成。
- 禁止继续手工拼临时 JAR 来跑原生测试。
- 测试、分发包、安装包必须来自同一构建产物。
- 记录测试 classpath、JAR hash、源码状态和构建日志。
- 修复 `r8-full` 的 `ClassNotFoundException`，不得通过跳过测试规避。

### 3.3 收口模块边界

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

### 3.4 收口设置和硬编码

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
- 安装路径

默认值只允许来自：

- `desktop-defaults.json`
- `AppSettings`
- `SettingsGateway`
- 明确的 platform capability

测试临时路径不得进入生产默认值。

## 四、测试流程的严谨性问题

### P0：测试结果和源码不是同一套产物

当前原生测试可能使用：

- 手工测试 classpath
- 临时 bundle/lib
- 旧 installDist
- 外部 JUnit/Hamcrest

结果是：

- 源码存在但模块未注册，测试仍然能“看起来”在跑
- 测试实际跑的是旧 JAR
- 新类缺失时只表现为 `ClassNotFoundException`
- 无法证明分发包和测试对应同一个提交

### P0：旧测试结果被继续引用

`r6` 的 45/45 已被 `r8` 的 45 项 7 失败推翻。  
任何测试结论必须绑定：

- 时间
- 源码状态
- 构建产物 hash
- 测试日志

### P1：测试 owner 与生产 owner 不一致

`platform/windows/test` 仍然承载大量 common/host 测试。  
这会让公共行为无法在 common 层独立验证，也让平台测试过重。

### P1：缺少源码 owner 检查

当前检查不会阻止：

- 有源码、无 `build.gradle.kts` 的目录
- 同一类名出现在多个模块
- 测试路径不在 owner 下
- 旧 build/resources/test 空壳残留

### P1：测试隔离不足

历史日志仍有：

```text
OverlappingFileLockException
```

说明数据库、目录、端口、锁文件还没有彻底隔离。

### P1：设置注入未完全验证

手机侧仍有 PowerShell 路径硬编码。  
测试也没有强制检查所有消费者是否都从 settings/profile 获取配置。

### P1：UI 测试容易偏实现

已有浏览器测试和 journey，但需要保证：

- 断言用户可见状态和可交互性
- 不只依赖截图
- 不只依赖内部 DOM 或源码文本
- loading、empty、streaming、delivery-pending、history-restored、error、stopped 都有覆盖

### P1：数据库测试缺少状态不变量

需要验证：

- delivery/receipt 幂等
- summary/reportReference/history speech 一致性
- 重启后读回
- 同一结果不重复播报
- 失败回滚
- 旧记录迁移

只测方法返回值不能证明数据库状态正确。

### P2：失败诊断不足

失败日志经常只有：

```text
ClassNotFoundException
JSONException
person/failed
```

缺少：

- 原始 stdout/stderr
- ticket / assignment / session / turn 关联
- classpath 清单
- JAR hash
- 分发包与测试包的对照

## 五、测试内容责任

测试内容的保留和补充由执行者自行决定。

执行者必须自己决定：

- 保留哪些旧测试
- 迁移哪些旧测试
- 重写哪些旧测试
- 删除哪些旧测试
- 补充哪些新测试
- 每类测试放在哪个 owner 下

执行者必须提交测试方案并说明：

- 覆盖的风险
- 未覆盖的风险
- 测试分层
- 数据库、目录、端口、浏览器上下文如何隔离
- 为什么删除或迁移测试不会降低风险覆盖
- 为什么测试结果能代表当前源码和当前构建产物

禁止：

- 修改断言来让代码通过
- 删除失败测试但不给替代覆盖
- 用跳过测试代替修复
- 依赖固定端口、固定用户目录、固定安装路径
- 共享可写数据库或目录
- 把公共行为全部塞进 Windows 原生测试

## 六、发版与减行顺序

### 第一优先级：重构完成

- 源码 owner 正确
- 构建图完整
- 测试 classpath 同源
- 模块边界检查通过
- 设置和硬编码收口

### 第二优先级：发版

- 生成 Windows/WSL 分发包
- 服务和资源加载正常
- 安装和恢复流程通过

### 第三优先级：发版后验证

- Windows 原生全量通过
- WSL 启动和核心流程通过
- 测试日志无 `ClassNotFoundException`
- 测试日志无 `OverlappingFileLockException`

### 第四优先级：减行

只有前三步完成后，才允许统计和申报减行。

减行统计必须：

- 相对共同基线
- 排除功能提交
- 排除 vendor、生成物和资产
- 区分搬迁、删除、新增适配层
- 绑定当前 commit、JAR hash 和测试日志

## 七、最终验收

出现以下任一情况，直接判定不合格：

- `app/desktop-host` 仍有源码但未注册构建
- 仍有重复 `ChiefOffice` / `SuperAgentWorkspaceHost`
- 仍有 `ClassNotFoundException`
- 仍有 `OverlappingFileLockException`
- 仍用手工 classpath 运行原生测试
- 仍引用旧 45/45 结果
- 仍把模块数减少当作减行
- 仍把测试通过当作可合并
- 仍把目录改名当作架构完成
- 仍硬编码端口、host、endpoint 或平台路径
- 用 `api`、`testImplementation`、`compileOnly`、反射、同包名或软链接绕过边界
- 没有修复旧实现就新增适配层
- 只给计划不修改代码
- 没有日志却声称完成

当前目标只有一个：

> 先让重构后的代码能稳定构建、发版并通过发版后测试。  
> 减行是后续收益，不是当前发版门槛。
