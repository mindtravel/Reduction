# 检查电脑上的 Codex 订阅登录

你在手机上说「让电脑改一处代码」。电脑先查选定的 Codex 是否用 ChatGPT 登录。若显示 API 密钥、未登录或检查失败，本次订阅模式就停在这里，现有账号不变。调度者和执行者都应在实际接单前检查各自选择的环境。Windows 的登录不能代替 WSL 的登录。

## 登录检查

```mermaid
stateDiagram-v2
  state "等待检查" as Idle
  state "核对账号" as Checking
  state "ChatGPT 已登录" as Ready
  state "请先登录" as SignedOut
  state "登录方式不符" as WrongAuth
  state "无法核对" as Unavailable
  [*] --> Idle
  Idle --> Checking: CS01 请求检查
  Checking --> Ready: CS02 确认订阅登录
  Checking --> SignedOut: CS03 尚未登录
  Checking --> WrongAuth: CS04 其他登录方式
  Checking --> Unavailable: CS05 检查失败
  Ready --> [*]
  SignedOut --> [*]
  WrongAuth --> [*]
  Unavailable --> [*]
```

CS01 用指定的本机程序通过标准输入输出启动 [Codex App Server](https://developers.openai.com/codex/app-server/)，握手后只发 `account/read`，关闭主动刷新。CS02 仅接受 `account.type=chatgpt`。CS03 要求明确的空账号，CS04 覆盖 API 密钥和其他身份。CS05 包括未安装、超时、协议错误和进程异常。只返回状态，丢弃原始响应与错误流，退出时回收本次进程。

检查只说明当前登录方式，不保证剩余额度、模型权限或实际执行成功。后续正式执行要在执行会话再次核对登录和提供方，禁止失败转用 API 密钥；调度者与执行者分线程，权限仍由工单控制。

## 验证

运行 `./gradlew :app:desktop-superagent-host:test --tests '*CodexSubscriptionTest'`。设置 `REDUCTION_CODEX_TRACE` 为临时文件绝对路径可导出脱敏状态，再运行 `node dev/checks/app/desktop-superagent-host/codex-subscription.mjs <临时文件>` 核对所有结果。独立验证真实账号时把 `REDUCTION_CODEX_EXE` 设为本机 Codex 可执行文件绝对路径。测试不发送模型请求，也不登录或登出。

## 在一个工作区试用

先在 Windows 运行 `codex login status`。只有 ChatGPT 登录可以继续。给启动 Reduction 的进程指定 `REDUCTION_CODEX_EXE` 为可信的 Windows 官方 codex.exe 绝对路径。再指定 `REDUCTION_CODEX_PROJECT=beta`，启动桌面 Beta 后，内部项目 beta 的调度和执行都用这份 CLI，其他项目保持原设置。退出后去掉这两个变量就恢复原来的配置。上线前先在隔离工作区验证，不把变量写成系统默认值。

也可以只设置程序路径，在已有的工作区管理入口读取 settings/eval 或 settings/executor，保留原有值和修订号，只将 model 改为 `{"provider":"codex-subscription","model":"default"}` 后按原流程保存。显式指定项目时两种角色都锁定到订阅。订阅不覆盖听写整理、识图、论文翻译等其他模型调用。会话含图片时本次请求停止，不能默默丢掉附件。

## 请求状态

```mermaid
stateDiagram-v2
  state "角色已选择" as Selected
  state "校验环境" as Checking
  state "停止" as Stopped
  state "结构化回答" as Answer
  state "交还工具请求" as Tool
  [*] --> Selected
  Selected --> Checking: CR01 请求角色推理
  Checking --> Stopped: CR02 拒绝不符环境或答复
  Checking --> Answer: CR03 收到文字
  Checking --> Tool: CR04 返回已声明工具
  Checking --> Stopped: CR05 取消请求
  Stopped --> [*]
  Answer --> [*]
  Tool --> [*]
```

CR01 检查本机程序、当前登录、工具开关和官方提供方。CR02 包括权限不明、登录改变、未声明调用、协议异常和不完整回复。CR03–04 只在临时线程完整结束后交给 Reduction，所有工具执行继续经过原有工单权限和回执。CR05 终止本次子进程。没有订阅时不会自动改用其他提供方。测试使用协议夹具，不代表真实额度或模型响应已经验证。

### 只读检查与限制

CR01 的本机检查还要实际创建两个不同的临时线程。每个线程只能读、不能联网，启动后重新检查账号。缺少线程编号或重复使用同一个编号不能算作双角色验证。检查到此为止，不发送 `turn/start`，不读取其他会话，也不能据此推断计费成功。

- 项目标识按完整字符串匹配，通配符无效。指定项目后，其他项目即使保存了订阅覆盖也不能借用该启动配置。Windows 进程必须能找到指定的 codex.exe。角色列表中的本地可用仅表示安装位置符合要求。
- 运行 `./gradlew :app:desktop-superagent-host:test --tests '*CodexRoleTest'`。Windows 设置了上述程序路径时，测试还会实际读取账号、检查本次进程是否禁用扩展和本机工具。测试不会提交真实推理。若设置了 `REDUCTION_CODEX_ROLE_TRACE`，用 `node dev/checks/app/desktop-superagent-host/codex-roles.mjs <临时文件>` 读取结果。
- 当前使用 [App Server](https://developers.openai.com/codex/app-server/) 的实验字段 `environments` 禁用本地环境，另设只读沙箱。版本升级后需复查。执行时每次都会转交本轮需要的完整文字历史和可用工具定义给 Codex，两角色共享 [ChatGPT 套餐限额](https://help.openai.com/en/articles/11369540-using-codex-with-your-chatgpt-plan)。若出现未识别的本机操作，放弃本轮结果。尚未进行真实模型验收。
