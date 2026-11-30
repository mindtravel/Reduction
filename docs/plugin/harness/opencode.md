# OpenCode Harness

在插件页启用 OpenCode 后，可从独立会话入口交办任务。OpenCode 使用自己的会话和执行记录。Agent Company 继续按工作区目录授权派单、调用工具和交付结果。关闭 OpenCode 后，Agent Company 的工作区仍可使用。

## 插件边界

OpenCode 的启用由插件页管理，可在该插件下设置默认会话编号。不指定目录时，Reduction 自动创建并复用软件内部的专用工作目录，用户无需配置路径，工具回执也不展示该物理路径。显式指定外部目录时仍须宿主授权；`write` 默认关闭，外部目录打开写入时要求该目录的 `writable` 为真。历史设置字段 `pcProject` 不再决定执行位置，`opencodeEnabled`、`opencodeWriteEnabled` 仅用于核对旧执行记录。

只有仍在执行或状态未确认的 OpenCode 运行需要先停止。全部历史运行已有终态时，修改 Company 的目录设置直接保存，宿主无需启动 OpenCode 执行端。

Agent Company 从绑定的工作区判断能否接单。OpenCode 插件不创建 Company 工单，Company 节点也不负责启动 OpenCode。历史执行证据继续由原执行器读取与停止。

## 独立启停状态

```mermaid
%%{init: {"layout": "elk"}}%%
stateDiagram-v2
    direction LR
    state "插件已关闭" as Disabled
    state "插件已启用" as Enabled
    [*] --> Disabled
    Disabled --> Enabled: OC01 启用 OpenCode
    Enabled --> Disabled: OC02 停用 OpenCode
    Disabled --> Disabled: OC03 Company 按工作区授权执行
    Enabled --> Enabled: OC04 OpenCode 与 Company 独立使用
```

| 边 | 可观察的判据 |
| --- | --- |
| OC01 | 插件管理回读 OpenCode 已启用，Company 的目录绑定和选择保持原值。 |
| OC02 | 插件管理回读 OpenCode 已关闭，新 OpenCode 调用被拒绝，Company 仍可接单。 |
| OC03 | 两个旧 OpenCode 开关均关闭时，绑定工作区仍能生成 Company 入口并完成调用。 |
| OC04 | 两套执行分别保存自己的身份和结果。插件选择不互相覆盖。 |

验收使用隔离配置和模型替身。检查实际插件回读、工具入口及工单回执。

## 内部工作目录

第一次不指定目录的任务只创建 `opencode/workspace`，后续任务和应用重开继续使用它。内部目录不加入用户的目录授权列表，配置、个人库和执行记录所在的父目录均不成为项目。显式外部目录依旧按原授权处理。

```mermaid
%%{init: {"layout": "elk"}}%%
stateDiagram-v2
    direction LR
    state "目录尚未准备" as Missing
    state "内部目录可用" as Available
    [*] --> Missing
    Missing --> Available: OC14 首次任务创建内部目录
    Available --> Available: OC15 后续任务复用内部目录<br/>OC17 重开后查询内部运行
    Missing --> Missing: OC16 拒绝替换链接或越界目录<br/>OC18 外部目录仍按授权选择
```

| 边 | 可观察的判据 |
| --- | --- |
| OC14 | 未配置任何外部目录，实际执行文件只写入专用内部目录，父目录资料不可读。 |
| OC15 | 第二次任务保留第一次写入的文件；宿主设置和授权列表保持原值。 |
| OC16 | 专用目录或其 OpenCode 父目录被软链、junction 或其他位置替换时拒绝启动和查询，不写入链接目标。 |
| OC17 | 重建宿主后可按运行编号读取原结果；回执只标注 `workspace: internal`，不输出内部 `directory` 路径。 |
| OC18 | 显式外部目录须精确匹配当前授权；只读授权拒绝写入，显式应用私有目录仍拒绝。 |

目录规则由宿主在启动和查询时检查；监督进程在实际挂载前再次核对内部路径。内部工作区可按本次 `write` 参数写入，父目录不因此获得读写权限。目录中的越界链接仍由挂载沙箱隔离。内部回执的正文、错误和诊断中的物理路径替换为内部目录标记。正文分页边界避开完整路径，游标仍指向原始记录的位置；诊断先匿名化再截取尾部，原始记录保留。回归使用临时软件数据目录与 CLI 替身，独立读回文件、执行记录和进程结果。

## 会话执行与恢复

```mermaid
%%{init: {"layout": "elk"}}%%
stateDiagram-v2
    direction LR
    state "尚未执行" as Ready
    state "OpenCode 执行中" as Running
    state "结果已保存" as Done
    state "执行已停止" as Stopped
    state "明确失败" as Failed
    [*] --> Ready
    Ready --> Running: OC05 启动已授权会话<br/>OC12 按真实目录授权挂载执行
    Ready --> Ready: OC06 缺执行端或目录授权
    Running --> Running: OC07 重试同一请求或重开后查询<br/>OC11 拒绝并发续用原生生成的会话
    Running --> Done: OC08 原生进程成功退出并保存结果
    Running --> Stopped: OC09 停止并确认进程退出<br/>OC13 停止后隔离子进程全部退出
    Running --> Failed: OC10 原生报错或监督进程丢失
    Done --> [*]
    Stopped --> [*]
    Failed --> [*]
```

`opencode` 工具提供 `start`、`status`、`stop`。`start` 保存 UUID 请求身份，相同请求重发返回同一运行，已在执行的会话拒绝并发续用。`status` 返回 OpenCode 原生会话编号、实际退出结果和正文续读位置。`stop` 先登记取消，再由原监督进程终止子进程组并保存退出回执。插件关闭和目录撤权同样先停止受影响执行。

每次执行保存在应用数据目录 `opencode/runs/<请求编号>`，该目录保存本次固定版本的启动脚本。原生事件中生成的会话编号写入独立记录，查询和续办读取这份记录。已有会话只能在原目录续办，运行中的同一会话拒绝第二次启动。监督进程独立于桌面应用，重启后可按原运行编号查询。活进程身份包含 PID 与内核启动计数，监督进程丢失时中断残留子进程并明确报告。

本机 Linux 或 Windows WSL 使用 `opencode run --pure --format json --dir <目录>`，可传 `--session` 续用会话。执行端从 PATH、`~/.opencode/bin/opencode` 或 `REDUCTION_OPENCODE_EXECUTABLE` 查找。OpenCode 继承自身登录与模型配置，通过原生 `OPENCODE_CONFIG_CONTENT` 权限约束读写，跨目录访问和交互式提问被拒绝。只读会话禁止 `edit` 与 `bash`。授权目录中另有嵌套授权目录或应用私有目录时，原生文件工具拒绝这些位置，Shell 也被关闭。

实际进程在 Bubblewrap 的独立挂载与 PID 命名空间中运行，项目挂载遵循读写设置，嵌套私有路径被覆盖为只读空目录。系统程序和 OpenCode 配置只读，OpenCode 自己的数据、缓存和状态目录用于登录与会话持久化。测试直接尝试项目读写、越界读取与私有路径访问，并创建脱离原进程组的子进程，停止后核对延迟写入不会发生。

隔离回归使用真实监督进程与 OpenCode 协议替身，检查请求去重、会话互斥、重开查询、取消后的实际进程消失、原生错误事件和缺执行端回执。在 WSL 或 Linux 执行 `python3 -B -m unittest discover -s dev/checks/plugin/harness -p test_opencode_harness.py -v`。其标准输出包含实际观测到的执行状态，可接入 `node dev/checks/plugin/harness/opencode-harness.mjs` 核对 OC05 至 OC13 的覆盖和反例。`:plugin:harness:opencode:test` 从宿主目录选择和回执中核对 OC14 至 OC18，`node dev/checks/plugin/harness/opencode-entry-contract.cjs` 从真实桌面入口验证零外部授权的创建、复用、查询和停止。安装了 OpenCode 时，测试也会在同一沙箱启动真实 CLI 并核对版本响应。插件启停由桌面 `ToolPluginsContract` 核对，Company 在 OpenCode 关闭时的接单由 Company 工单契约核对。
