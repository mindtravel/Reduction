# 工作区权限保存的真实桌面回归

用户收窄 A 工作区的写权限时，保存成功必须晚于 A 的原执行资源退出。另一个不相交的 B 工作区应继续工作。手机和界面携带旧 scope 的控制请求必须拒绝，不能控制同名的新工作区。

本回归启动隔离的 MainKt 桌面进程，通过真实 HTTP bridge 保存设置、提交原消息和调用任务控制。只把 DeepSeek 提供方替换为本机 SSE 服务；工具执行、设置保存、配对授权、Core SQLite 和进程退出均来自应用。文件保存在测试 profile，使用独立 data/config/home，不安装或发布应用。

## 控制入口

~~~mermaid
stateDiagram-v2
  direction LR
  state "实际 Shell 已运行" as Running
  state "旧 scope 已拒绝" as Refused
  state "取消且进程已退出" as Stopped
  [*] --> Running
  Running --> Refused: PC01 UI 拒绝旧 scope<br/>PC02 私有入口拒绝旧 scope
  Running --> Stopped: PC03 UI 使用当前 scope 取消
  Refused --> [*]
  Stopped --> [*]
~~~

PC01/PC02 必须由现存路由返回 400/403/409，404 不算有效拒绝。拒绝后从独立只读 SQLite 连接读回同一 Ticket，不能出现 human/stopped，原 Shell 仍应推进计数。PC03 检查 `/chief/cancel` 的实际 HTTP 成功、原 Ticket 的人工停止状态，以及宿主 OS 所见的实际进程退出。

## 权限保存

~~~mermaid
stateDiagram-v2
  direction LR
  state "A 与 B 正在写入" as Running
  state "实际保存请求已发出" as Saving
  state "A 已退出且设置已保存" as Saved
  state "B 独立工作已确认" as Independent
  [*] --> Running
  Running --> Saving: PS01 请求收窄 A 写权限
  Saving --> Saved: PS02 原进程退出早于保存成功
  Saved --> Independent: PS03 不相交 B 保持运行
  Independent --> [*]
~~~

模型调用真实 shell 写入 started、progress 和 release 标记。独立观察器通过宿主 /proc 识别带本轮唯一标记的命令及其父进程，用 pidfd 记录每个 PID/start-time 身份的退出；Bubblewrap 的内部 PID 不作为宿主身份。第一版运行于 Linux/WSL 的实际桌面后端，并明确记录该平台，不能作为 Windows 宿主执行已验的结论。

保存请求使用本轮 loadSettings 返回的原值、settingsContext 和提议值。保存回执到达后立即记录 OS 状态，再通过 SettingsFixture 的独立 JVM 解密读回真实设置。PS02 同时检查 A 的全部已观察资源退出时间、回执成功、读回 writable=false 和之后没有新增 progress。PS03 检查 B 原进程仍在、计数继续增长，随后由 release 文件正常结束。

每个条件独立记录。一个路由失败不会使后续独立场景被写成成功；无法取得设置、模型、真实进程或 SQLite 证据时保留 setup failure。负例会篡改当前 scope、保存回执前的进程状态和 B 计数，验证器必须拒绝。权限变化不应人工结束 Ticket、切换空 Core 或丢失待发通知；本首版核验 HTTP 控制和资源停止，完整持久身份连续性由 owner 回归独立覆盖。单次观察到退出早于保存回执，不等于已证明所有调度下都存在停止屏障，仍需受控的清理失败和 prepare 场景。

## 执行与证据

Root 先串行构建当前 :platform:windows:installDist 和 :platform:windows:testClasses。本脚本不启动 Gradle，启动前复制并计算候选 JAR 的 SHA-256；测试类只用于独立设置读回。

~~~sh
REDUCTION_TEST_JAVA=/path/to/jdk17/bin/java \
REDUCTION_TEST_LIBRARY=/path/to/frozen/lib \
node dev/checks/platform/windows/superagent-permission-save.cjs /path/to/new-evidence

node dev/checks/platform/windows/verify-superagent-permission-save.mjs /path/to/new-evidence/observed.json /path/to/report.json
~~~

观测文件包含 HTTP 请求/回执、只读 Core 快照、独立设置读回、实际模型工具调用、宿主进程身份与退出时间、文件计数、候选和测试源码摘要。失败仍保留完整 profile 和日志。清理只写本轮 release 标记并关闭本轮 MainKt/观察器，不修改已有应用资料。
