# 手机公网同步

手机通过已核对 SSH 指纹的公网中继连接时，在电脑设置的手机授权面板选择「连接手机并共享 Assistant 权限」，再将一次性连接码粘贴到手机的「电脑连接」。连接码有效五分钟。电脑和手机分别加密请求与回执，传输成功后使用本机保存的配对密钥。连接码应通过本人可控的渠道传递。也可以使用已核对指纹的直连 SSH 配对个人库，再在电脑上授权 Assistant。

此后可切换到公网主机、SSH 端口和专用账号 `reduction-sync`。先通过可信渠道核对中继的 SSH 主机指纹。已配对手机通过中继读取电脑的库 ID，再用双端持有的密钥加密目录和缺失原件的数据块。统一使用独立方向密钥及随机 AES-GCM nonce。接收方在本机暂存分块并核对 SHA-256，再以同一事务提交原件、记录和回执。中断后从已持久化的位置重试。个人库 v3 需要同步升级两端和中继。

## 连接路径

1. 手机的 SSH 公钥可读取 `GET /personal/health`，并发送加密的配对、同步和工作区请求，配对使用 `POST /personal/join`，目录和原件分块分别使用 `POST /personal/exchange` 和 `POST /personal/parts`，工作区使用 `POST /control/exchange`。
2. 中继在本机回环端口 18782 接受请求，经反向 SSH 隧道送到 Windows 回环监听器（默认 18781）。监听器验证专用 Bearer 凭据。
3. 监听器检查密文包的协议、字段和编码，再将密文转至原生后端（默认 8780）。密钥登记路由 `/personal/pair` 仅可从电脑本地及可信直连 SSH 使用。
4. 两端交换所有已保存的个人卡片、附件原件、待办、消息、建议、分享规则与可同步偏好。探测只读库 ID 和协议版本。Chief 在桌面工作区运行。

## 安装

在桌面新建专用 SSH 密钥对并在本机保存私钥。准备经用户确认的手机公钥、桌面隧道公钥和 32 字节安全随机数的 64 位十六进制编码。Windows 与公网主机各持一份该随机凭据，按各自服务账户限制文件读取。通过已经核验主机指纹的管理 SSH 连接传送部署脚本和所需的公钥与凭据。

在公网 Linux 主机中以管理员身份从本目录运行：

~~~sh
bash install-server.sh phone.pub desktop-tunnel.pub relay-token
~~~

脚本仅为专用账户设置 SSH 策略，先检查 sshd 配置再 reload。首次创建账号时使用独立家目录；已经存在的同名账号必须属于此服务。用管理 SSH 读取 /etc/ssh/ssh_host_*_key.pub 的 SHA-256 指纹，并将已经独立核验的主机公钥保存为桌面专用 known_hosts 文件。

在 Windows PowerShell 中运行：

~~~powershell
.\install-windows.ps1 -HostName <公网主机> -InterfaceAlias <到公网主机的网卡> -IdentityFile <本机专用私钥> -KnownHostsFile <固定主机公钥文件> -TokenFile <本机凭据文件>
~~~

桌面运行时从 installation.json 读取 Python。启动配置写入 %LOCALAPPDATA%\Reduction\public-sync.json，由当前用户任务计划程序中带安装身份的 Reduction-PublicPhoneSync 任务负责登录启动及异常恢复。网络中断后，监督进程会重新获取指定网卡的源地址并建立 SSH 隧道。用桌面安装器的 -BackendPort 设置桌面启动端口，公网同步安装器默认沿用这个端口。同步监听端口用 -LocalPort 指定，公网 SSH 端口用 -Port 指定。这条路径只依赖 Windows 本机运行时、网络、云端 SSH 和获准的手机公钥。

用安装目录的 `public-sync/owner.ps1 -Operation Stop -InstallDir <目录>` 持久停用；用 `-Operation Start` 再启用，`-Operation Inspect` 查看期望状态和调度任务。停用不会删除配对、密钥或配置。异常退出最多等待一个一分钟调度间隔再恢复；因此手机仍须通过端到端探测判断此刻是否可用。

## 已部署中继的 v3 固定命令升级

现有固定命令的 SHA-256 为 `7b67cbbb013b45af6dd6fc1abe2cbb4f638e0f132e6bb142fb4d7694b81fa0a5` 时，使用 [单文件更新器](update-phone-command.py) 增加 `POST /personal/parts`。更新后的摘要为 `6f9c28a0ae016fc17f51458980c206cc3092790b1371dd80d146bf2a5c06b7d2`。更新器保留属主、组、权限和扩展属性，在同目录保存经摘要核对的旧文件，用原子替换发布。每次核验同时检查旧路由、分块路由和拒绝直连配对的规则。

在 Linux 或 WSL 的仓库根目录运行隔离演练。

~~~sh
python3 -I -B platform/windows/public-sync/update-phone-command.py rehearse --target "$PWD/platform/windows/public-sync/phone-command.py"
~~~

正式发布获准后，使用已核对主机指纹的管理 SSH 连接。下面的 `ADMIN` 由操作者设置为现有管理账号与主机。更新器通过标准输入执行。

~~~sh
updater=platform/windows/public-sync/update-phone-command.py
ssh -T -o BatchMode=yes -o StrictHostKeyChecking=yes "$ADMIN" 'sudo -n /usr/bin/python3 -I -B - check' < "$updater"
ssh -T -o BatchMode=yes -o StrictHostKeyChecking=yes "$ADMIN" 'sudo -n /usr/bin/python3 -I -B - apply' < "$updater"
ssh -T -o BatchMode=yes -o StrictHostKeyChecking=yes "$ADMIN" 'sudo -n /usr/bin/python3 -I -B - check' < "$updater"
~~~

升级后核对 `after` 为新摘要、`parts=true`、`direct_pair=false`、`rollback_ready=true`。两端及 Windows 监听器升级后可用手机「测试」读回健康状态。需要撤回本次固定命令时运行下面两步，核对 `after` 恢复为旧摘要、`parts=false`。该操作的范围限于 Linux 中继的固定命令，个人库 SQLite 的版本回退需使用对应版本的备份。

~~~sh
ssh -T -o BatchMode=yes -o StrictHostKeyChecking=yes "$ADMIN" 'sudo -n /usr/bin/python3 -I -B - rollback' < "$updater"
ssh -T -o BatchMode=yes -o StrictHostKeyChecking=yes "$ADMIN" 'sudo -n /usr/bin/python3 -I -B - check' < "$updater"
~~~

## Windows 转发服务生命周期

用户启用手机转发后，即使监督进程异常退出，Windows 任务计划程序也会恢复它。主动停用会先保存停止意图；安装升级会保存带事务身份的暂停。恢复只能解除原事务的暂停，不能覆盖暂停期间的用户停用。

任务计划程序是监督进程的唯一恢复所有者。每份安装用规范化安装目录和当前用户 SID 派生任务名、互斥量和停止事件；另一安装、测试夹具和正式服务互不操作。监督进程负责本实例监听器与 SSH 子进程，任务仍须满足当前用户交互登录和持久 Running 意图。监听成功只代表本机监听可用，不能声明远端隧道或手机已连通。

```mermaid
%%{init: {"layout": "elk", "state": {"rankSpacing": 140, "nodeSpacing": 140}}}%%
stateDiagram-v2
    direction LR
    state "已停用" as Stopped
    state "运行意图生效" as Running
    state "安装事务暂停" as Paused
    [*] --> Stopped
    Stopped --> Running: RL01 显式启用
    Running --> Running: RL02 监督进程异常退出后恢复<br/>RL03 子进程异常退出后恢复<br/>RL04 重复启动保持单实例
    Running --> Stopped: RL05 主动停用并确认进程退出
    Running --> Paused: RL06 安装事务暂停
    Paused --> Running: RL07 同事务恢复且运行意图仍有效
    Paused --> Stopped: RL08 暂停期间停用后完成事务
    Stopped --> Stopped: RL09 停用状态经过调度仍不启动
```

RL02 必须杀死真实监督进程并观察任务计划程序恢复后的新 PID；RL03 核对真实监听器退出与替换。RL04 检查任务身份、互斥量和实际监听 PID。RL05、RL06、RL08、RL09 检查持久期望、任务禁用及进程退出，等待超过一次调度间隔仍不得复活。RL07 核对事务 token、后端健康及恢复后的安装身份。所有检查同时保留另一个独立实例作为反证。

运行 `windows-relay-lifecycle.ps1 -Python <解释器> -EvidenceDir <空证据目录>`，再用 `node dev/checks/platform/windows/relay-lifecycle.mjs <回执>` 校验 RL01–RL09 的真实观测。带 `-RelayJava` 时，监督进程、监听器和隧道的身份与启动次数来自 `--operation Status` 读取的 `status.json`；监听端口、健康请求和实际进程退出仍由脚本独立核对。既有 `windows-relay-contract.ps1` 使用正式 owner/supervisor 继续覆盖升级、回滚、排空在途请求和外部监听器拒绝。

## 验证

Windows 发布包会在已有 `public-sync.json` 的安装目录升级本机转发器。安装事务先保存旧 `serve.py`，暂停接收请求并等候旧请求结束；新后端通过身份核对后，再从原回环端口验证 v3。安装回滚或执行 `-Recover` 时会恢复原脚本和原运行状态。SSH 主机、网卡、专用密钥、凭据文件、登录启动项及配对记录继续使用原配置。

包内 `public-sync/phone-command.py` 与 `install-server.sh` 供公网主机管理员维护服务端使用。公网 SSH 固定命令也需要支持 `/personal/parts`。本机升级只处理 Windows 转发器，服务端可在保留既有账户、强制命令路径与公钥授权的情况下单独更新。

在仓库根目录运行 `python -B platform/windows/public-sync/test_personal_relay.py`，测试会创建临时回环监听器。使用 `./gradlew :data:test` 验证整库事务、配对、密文篡改、重试、离线改名和原件内容。手机「电脑连接 → 测试」显示最近一次成功探测的时刻。
