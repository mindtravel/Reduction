# 手机和电脑互联：扫一次码，经服务器转接

你在电脑上点“连接手机”，屏幕出现一个二维码。手机扫一下，以后在任何网络下都能和这台电脑同步对话和卡片、派活、取应用更新，不用再扫。没有账号，没有登录。

两台设备之间隔着你的服务器，它只负责把加密的包从一头递到另一头，看不到内容，也改不了内容而不被发现。想断开某台手机时，在电脑上点“移除”，它立刻失效。

```mermaid
flowchart LR
  Q["电脑出二维码"] ==> S["手机扫码"] ==> K["两边各存一把长期密钥"]
  K ==> P["手机"] <==>|"密文"| R["你的服务器<br/>只转发"] <==>|"密文"| C["电脑"]
  C -.->|"移除这台手机"| X["转接立刻拒绝它"]
  classDef main fill:#174c4c,color:#fff,stroke:#123f3f,stroke-width:3px;
  class K main;
```

状态：**已按本设计实现**。它把原来的三套连法（局域网/Tailscale 直连、云配对、账号登录）收成一套，并去掉账号。

## 现在哪里不对

| 现状 | 问题 |
| --- | --- |
| 扫码后服务器给手机一个 30 天的转接令牌，没有续期 | 30 天后必须回到电脑前重新扫码 |
| 在电脑上移除手机后，旧令牌仍能用到过期 | 不能立刻断开 |
| 服务器上同时跑着账号注册、登录、设备列表和网页 | 没有人用；手机端的账号连接路径其实没有接线 |
| 电脑为转接起两个进程，带暂停令牌、状态文件和 68 秒的退出等待 | 转接只需要一条保持连接的隧道 |
| 应用更新只在直连时能取 | 只能走转接的人取不到更新 |
| 更新清单经服务器转述，手机只核对转述的校验和 | 服务器或途中的人可以换掉安装包 |

## 一把钥匙管全部

扫码时电脑生成一把 32 字节的长期配对密钥，两边各存一份。这把钥匙现在已经存在，同步内容就是用它加密的。此后所有事情都只认它：

- **谁能用转接**：手机每次请求带一个由配对密钥算出的凭证；电脑把“允许的手机”告诉服务器。没有单独的、会过期的转接令牌。
- **内容保密**：每个包用配对密钥加密，绑定“这台电脑的库 + 这台手机 + 用途”。服务器转发的是密文。
- **防重放**：每个包带一个只增不减的序号，对方记住见过的最大值，旧包直接丢弃。现在只有配对和控制指令有防护，普通同步没有。
- **更新可信**：更新清单由电脑用配对密钥签名，手机验签后才下载；安装包的校验和写在已签名的清单里。服务器换不了清单，也换不了安装包。

服务器不保存任何能解密内容的东西。它知道的只有：哪台电脑在线、哪些手机被允许找它。

## 配对与撤销

```mermaid
stateDiagram-v2
  direction LR
  state "未配对" as None
  state "等待扫码" as Offered
  state "已配对" as Paired
  state "已撤销" as Revoked
  [*] --> None
  None --> Offered: PR01 电脑出码（5 分钟有效，一次性）
  Offered --> Paired: PR02 手机扫码，双方存下长期密钥
  Offered --> None: PR03 过期或被作废
  Offered --> None: PR04 连接码错误
  Paired --> Paired: PR05 经转接交换一个密封包
  Paired --> Paired: PR06 重放或篡改的包被丢弃
  Paired --> Paired: PR07 隔了很久再用，照常可用
  Paired --> Revoked: PR08 电脑移除这台手机
  Revoked --> Revoked: PR09 被移除的手机再请求，转接拒绝
  Revoked --> Offered: PR10 重新出码
```

| 边 | 能区分结果的证据 |
| --- | --- |
| PR01 | 电脑本机生成 128 位连接码；服务器上没有这个码的明文 |
| PR02 | 手机与电脑的个人库里各有同一把配对密钥；服务器存储里搜不到它 |
| PR03 | 过期后的扫码返回失败；两边都没有新密钥 |
| PR04 | 错误的码返回失败；电脑的失败计数增加，连续失败后这次出码作废 |
| PR05 | 电脑收到的包能用配对密钥解开且序号大于已见；服务器日志里只有密文长度 |
| PR06 | 把同一个包再发一次，或改动任一字节：接收方丢弃并记一条诊断，业务状态不变 |
| PR07 | 把时钟拨到 31 天后，同一台手机不重新扫码就能完成 PR05 |
| PR08 | 电脑的允许名单里没有这台手机；服务器上它的凭证记录被删除 |
| PR09 | 被移除手机的请求在服务器就被拒，没有到达电脑 |
| PR10 | 新密钥与旧密钥不同；旧密钥加密的包被丢弃 |

## 更新经转接

```mermaid
stateDiagram-v2
  direction LR
  state "电脑有新版" as Offered
  state "清单已验签" as Trusted
  state "已取得字节" as Fetched
  state "已交给更新状态机" as Handed
  [*] --> Offered
  Offered --> Trusted: UR01 手机取到清单并验签通过
  Offered --> Offered: UR02 签名不对，丢弃
  Trusted --> Fetched: UR03 分段取文件，可续传
  Trusted --> Trusted: UR04 中断，保留已下载部分
  Fetched --> Offered: UR05 校验和与已签清单不符，丢弃
  Fetched --> Handed: UR06 交给更新状态机
  Handed --> [*]
```

| 边 | 能区分结果的证据 |
| --- | --- |
| UR01 | 清单上的签名用配对密钥验证通过；版本号大于本机 |
| UR02 | 服务器改动清单任一字节后，手机不发出任何文件请求 |
| UR03 | 服务器收到带起始偏移的请求并流式转发，不落盘；电脑端同一文件被分段读出 |
| UR04 | 断开后手机保留部分文件；重连后的请求从已有偏移开始 |
| UR05 | 服务器替换文件字节后，手机不进入“可以安装” |
| UR06 | 之后与 [应用更新](../../platform/android/update.md) 的 U06、U09 相同 |

同一局域网或 Tailscale 能直连时，手机直接向电脑取，不经服务器；取不到再走转接。两条路用同一份已签名的清单，所以不是两套更新。

流量：整包约 77 MB、补丁约 7 MB，每次更新经服务器转发一次。平时优先下补丁。

## 三样东西各剩什么

| | 之后 |
| --- | --- |
| 服务器 | 一个小服务：核对连接码、登记允许的手机、转发密文、转发更新字节。接口：配对信息、兑换连接码、健康检查、同步的加入/交换/分片/控制、更新的清单/文件、撤销。存储：允许的手机及其凭证摘要 |
| 电脑 | 桌面后端自己核对来自转接的请求；后台保持一条通往服务器的隧道，断了重连。不再有单独的转发进程、暂停令牌、状态文件 |
| 手机 | 一个“电脑连接”：扫码。能直连就直连，否则走转接，对上层是同一个接口 |

## 删除

账号的全部：服务器上的注册、登录、会话、设备码、网页和密码算法；应用里的账号设置、登录界面、账号会话存储和账号网关。电脑上的转发进程及其看护逻辑、暂停与状态文件、相应的 Windows 脚本。手机上“云配对”与“直连”各自一套的网关，合成一个。

## 升级时

不做新旧兼容：服务器、电脑、手机三处一起换成新版。

- 换完后重新扫一次码。旧的 30 天令牌、云配对文件、账号会话文件一律不再读取，手机启动时发现它们就删除。
- 新版服务不接受旧版手机或旧版电脑的请求，旧客户端会得到明确的“版本过旧”答复，而不是模糊的失败。
- 顺序：先装新版电脑，再在服务器上换新版服务，最后装新版手机并扫码。服务器那一步由你执行。

## 实现约定

- 凭证 = 用配对密钥对“电脑库标识 + 手机标识 + 用途”做带密钥的摘要；服务器只存它的再摘要，用于在不解密的前提下判断“这台手机被允许”。
- 序号按“方向 + 用途”各自递增，持久化；接收窗口只前进。
- 更新清单的签名覆盖全部字段，包括每个文件的名字、大小和校验和。
- 转发文件用流式与分段，单次请求有大小上限，整体靠多次带偏移的请求完成；服务器的读写超时按块计。
- 桌面后端对转接来的请求与本机回环来的请求使用同一套处理代码，只有“请求从哪来、凭证是否通过”不同。

## 隧道保持与重连

电脑的后台线程自己保持一条通往服务器的小隧道。手机请求从服务器沿这条隧道送到电脑，电脑用同一套处理代码回答后原路送回；隧道断了，电脑自己重新连上，手机请求在服务器得到明确的“电脑不可用”。

```mermaid
stateDiagram-v2
  direction LR
  state "未连接" as Offline
  state "连接中" as Connecting
  state "隧道在线" as Online
  state "等待重连" as Reconnecting
  state "已关闭" as Closed
  [*] --> Offline
  Offline --> Connecting: TN01 桌面启动并读取转接配置
  Connecting --> Online: TN02 握手成功且桌面身份通过
  Connecting --> Reconnecting: TN03 握手失败、被拒绝或超时
  Online --> Reconnecting: TN04 连接断开或服务器重启
  Reconnecting --> Connecting: TN05 到达退避时间
  Online --> Closed: TN06 用户退出桌面程序
  Connecting --> Closed: TN07 连接中用户退出桌面程序
  Reconnecting --> Closed: TN08 等待重连时用户退出桌面程序
  Closed --> [*]
```

| 边 | 能区分结果的证据 |
| --- | --- |
| TN01 | 配置存在时桌面发起一次出站连接；没有配置时保持未连接且不启动后台线程 |
| TN02 | 服务器健康检查后能通过隧道把健康请求送到桌面并收到个人库库标识 |
| TN03 | 旧版本或错误凭据的连接在握手时被拒，桌面按有上限的退避重连，不把手机请求送进隧道 |
| TN04 | 服务器关闭连接后，桌面在下一个重连窗口内建立新连接；期间手机请求得到 503，未到达桌面 |
| TN05 | 重连使用递增且封顶的等待，成功后等待重置；所有等待受关闭信号打断 |
| TN06 | 在线时桌面关闭后不再重连，未完成的请求立即失败而不是挂起 |
| TN07 | 握手期间关闭会取消这次握手并且不再重连 |
| TN08 | 等待重连期间关闭会取消定时等待并且不再建立新连接 |

## 手机直连和转接切换

手机只有一个「电脑连接」。二维码带 Tailscale 路由时先走直连 SSH，直连不可用再走转接；只有连接码时直接走转接。两条路传的是同一套签名清单、密封包和递增序号，对上层是同一个接口。

```mermaid
stateDiagram-v2
  direction LR
  state "未连接" as Offline
  state "直连中" as Direct
  state "转接中" as Relay
  state "切换检查" as Checking
  [*] --> Offline
  Offline --> Direct: DT01 配置了直连路由且 SSH 已核对并通过
  Offline --> Relay: DT02 扫码只提供连接码或没有直连路由
  Direct --> Checking: DT03 直连请求中断
  Checking --> Relay: DT04 已持有配对密钥时转接接管同一个密封请求
  Relay --> Checking: DT05 转接不可用或凭证被撤销
  Relay --> Direct: DT06 直连恢复可用
  Direct --> Direct: DT08 同一个密封请求经直连完成
  Relay --> Relay: DT09 同一个密封请求经转接完成
```

| 边 | 能区分结果的证据 |
| --- | --- |
| DT01 | 使用已核对指纹的 SSH 会话读健康和交换密封包 |
| DT02 | 手机只用连接码向服务器核对连接码并取得回复，记录里没有 SSH 请求 |
| DT03 | 直连命令记录到传输失败，业务结果尚未提交 |
| DT04 | 紧随直连失败的同一个密封请求经服务器到达电脑，业务结果相同 |
| DT05 | 撤销后转接请求在服务器返回未认证，电脑没有收到该请求 |
| DT06 | 直连恢复后下一次请求重新使用 SSH，转接记录不增加 |
| DT08 | 直连成功的回执来自已核对 SSH 会话，没有服务器请求 |
| DT09 | 转接成功的回执来自服务器转接，请求和回执都是同一套密封包 |

## 换装步骤

不做新旧兼容：电脑、服务器、手机三处一起换，换完重新扫一次码。以下是操作者在自己的电脑、服务器和手机上执行的步骤；集成前先在隔离环境演练同样的备份和验证。全程不卸载手机旧应用，不删除电脑个人库。

### 1. 先换电脑（先备份）

设 `$install` 为现有安装目录（默认 `%LOCALAPPDATA%\Reduction`，内测或历史安装以其中的 `installation.json` 为准）。读出旧配置位置、个人库位置和端口，并在原位置之外保留一份带时间戳的目录副本：

~~~powershell
$install = "$env:LOCALAPPDATA\Reduction"
$old = Get-Content -LiteralPath (Join-Path $install 'installation.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$config = $old.ConfigDir
$data = $old.DataDir
$port = [int]$old.BackendPort
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$backup = Join-Path $env:USERPROFILE "Reduction-backup-$stamp"
New-Item -ItemType Directory -Path $backup | Out-Null
Copy-Item -LiteralPath $install -Destination (Join-Path $backup 'Reduction') -Recurse
Copy-Item -LiteralPath $config -Destination (Join-Path $backup 'config') -Recurse
Copy-Item -LiteralPath $data -Destination (Join-Path $backup 'data') -Recurse
foreach ($extra in @('public-sync.json', 'public-sync')) {
  $path = Join-Path $install $extra
  if (Test-Path -LiteralPath $path) { Copy-Item -LiteralPath $path -Destination $backup -Recurse }
}
$oldTask = Join-Path $env:LOCALAPPDATA 'Reduction\public-sync'
if (Test-Path -LiteralPath $oldTask) { Copy-Item -LiteralPath $oldTask -Destination (Join-Path $backup 'localappdata-public-sync') -Recurse }
Get-ScheduledTask -TaskName 'Reduction-PublicPhoneSync-*' -ErrorAction SilentlyContinue |
  ForEach-Object { Export-ScheduledTask -TaskName $_.TaskName | Set-Content -LiteralPath (Join-Path $backup ($_.TaskName + '.xml')) }
~~~

生成服务端和桌面共享的 64 位十六进制随机数 `desktop-relay.token`，写入桌面配置目录；把同一份字节通过本人可控的管理通道传到服务器，步骤 2 会把它放到 `/etc/reduction-account/desktop.token`。再写入 `relay-client.json`，两份文件只允许当前用户读取：

~~~powershell
$bytes = New-Object byte[] 32
[Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
$token = -join ($bytes | ForEach-Object { $_.ToString('x2') })
$tokenPath = Join-Path $config 'desktop-relay.token'
[IO.File]::WriteAllText($tokenPath, $token + "`n")
@{url='https://ai.7-sunday.com/Reduction/relay'; tokenFile=$tokenPath} |
  ConvertTo-Json -Compress | Set-Content -LiteralPath (Join-Path $config 'relay-client.json') -Encoding ASCII
foreach ($file in @($tokenPath, (Join-Path $config 'relay-client.json'))) {
  icacls $file /inheritance:r /grant:r "$($env:USERNAME):(F)" | Out-Null
}
~~~

从新解压的 Windows 安装包目录运行升级安装（安装器校验并复制封存字节，自动停旧进程并启动新版；`-InstallDir` 指向同一安装目录，其他已保存选项会沿用）：

~~~powershell
.\install-package.ps1 -InstallDir $install
~~~

删除已随新版移除的旧计划任务和旧脚本目录（删除前已在备份里），然后启动新版桌面并核对隧道配置已加载：

~~~powershell
Get-ScheduledTask -TaskName 'Reduction-PublicPhoneSync-*' -ErrorAction SilentlyContinue |
  Unregister-ScheduledTask -Confirm:$false
Remove-Item -LiteralPath (Join-Path $env:LOCALAPPDATA 'Reduction\public-sync') -Recurse -Force -ErrorAction SilentlyContinue
Start-Process -FilePath (Join-Path $install 'Reduction.vbs')
~~~

验证：

~~~powershell
$health = Invoke-WebRequest -UseBasicParsing -Uri "http://127.0.0.1:$port/personal/health" -Headers @{'X-Reduction'='1'}
$health.Content
Get-Content -LiteralPath (Join-Path $config 'relay-client.json') -Raw
Get-ScheduledTask -TaskName 'Reduction-PublicPhoneSync-*' -ErrorAction SilentlyContinue
~~~

`/personal/health` 返回 `personal-library-v3` 和同一个个人库标识；`relay-client.json` 的 `url`、`tokenFile` 正确且令牌文件存在；旧计划任务查询为空。打开设置里的「手机委派授权」，生成一个连接码，确认二维码正常显示。

若电脑启动失败：停止新进程，恢复备份的安装目录和配置目录，再按原安装器启动旧版。验证旧版启动后原来的卡片库可读：

~~~powershell
& (Join-Path $install 'start-windows.ps1') -InstallDir $install -Stop
Remove-Item -LiteralPath $install -Recurse -Force
Copy-Item -LiteralPath (Join-Path $backup 'Reduction') -Destination $install -Recurse
Remove-Item -LiteralPath $config -Recurse -Force
Copy-Item -LiteralPath (Join-Path $backup 'config') -Destination $config -Recurse
Remove-Item -LiteralPath $data -Recurse -Force
Copy-Item -LiteralPath (Join-Path $backup 'data') -Destination $data -Recurse
& (Join-Path $install 'start-windows.ps1') -InstallDir $install
~~~

恢复后检查 `http://127.0.0.1:$port/personal/health` 返回原库标识，打开应用能读到原卡片。

### 2. 再换服务器（先备份）

在仓库根目录构建要部署的静态文件并核对摘要（此时不覆盖正在运行的服务）。本机没有 Go 1.26.11 时先安装该工具链；`go.mod` 也锁定 `toolchain go1.26.11`：

~~~sh
cd services/account
GOTOOLCHAIN=go1.26.11 go test ./...
GOTOOLCHAIN=go1.26.11 CGO_ENABLED=0 GOOS=linux GOARCH=amd64 GOAMD64=v1 \
  go build -buildvcs=false -trimpath -o /tmp/reduction-relay .
sha256sum /tmp/reduction-relay
~~~

产物 `/tmp/reduction-relay` 是可直接复制到服务器运行的单文件静态程序；记下它的 SHA-256，并核对测试通过。步骤 2 的替换命令会把同一文件安装到 `/usr/local/libexec/reduction-account/account`。

在服务器上以管理员身份备份数据库、配置、凭据、旧二进制、systemd 单元和 Caddy 配置校验所需文件：

~~~sh
stamp=$(date +%Y%m%d-%H%M%S)
backup=/var/backups/reduction-relay-$stamp
install -d -m 700 -o root -g root "$backup"
cp -a /var/lib/reduction-account/account.db "$backup/account.db.bak"
cp -a /etc/reduction-account "$backup/etc-reduction-account.bak"
cp -a /usr/local/libexec/reduction-account/account "$backup/account.bin.bak"
cp -a /etc/systemd/system/reduction-account.service "$backup/reduction-account.service.bak"
cp -a /etc/caddy/Caddyfile "$backup/Caddyfile.bak"
~~~

把步骤 1 在电脑上生成的同一份 `desktop-relay.token` 传到服务器临时位置（如 `/tmp/desktop-relay.token`，只允许管理员读取）。停止服务，替换二进制、systemd 单元和桌面凭据，写入只含个人库标识和凭据路径的 `sync.json`，再启动：

~~~sh
systemctl stop reduction-account.service
install -o root -g root -m 755 /tmp/reduction-relay /usr/local/libexec/reduction-account/account
install -o root -g root -m 644 services/account/deploy/reduction-account.service /etc/systemd/system/reduction-account.service
install -d -m 750 -o root -g reduction-account /etc/reduction-account
install -o root -g reduction-account -m 640 /tmp/desktop-relay.token /etc/reduction-account/desktop.token
cat > /etc/reduction-account/sync.json <<'EOF'
{"library":"<步骤 1 的健康检查返回的个人库标识>","tokenFile":"/etc/reduction-account/desktop.token"}
EOF
chown root:reduction-account /etc/reduction-account/sync.json
chmod 640 /etc/reduction-account/sync.json
rm -f /tmp/desktop-relay.token
systemctl daemon-reload
systemctl start reduction-account.service
~~~

验证程序健康，并确认旧接口和旧客户端得到明确答复：

~~~sh
curl -fsS http://127.0.0.1:18794/Reduction/relay/healthz
curl -sS -o /dev/null -w '%{http_code}\n' -H 'X-Reduction-Relay: 1' http://127.0.0.1:18794/Reduction/account/api/session
curl -sS http://127.0.0.1:18794/Reduction/account/api/session
systemctl is-active reduction-account.service
~~~

预期 `healthz` 返回 `{"status":"ok"}`，旧接口返回 `426` 且响应包含 `client_version_too_old` 与“版本过旧”文字。把反向代理切到 `/Reduction/relay/` 并验证公网入口：

~~~sh
sha256sum /etc/caddy/Caddyfile
python3 -I -B services/account/deploy/publish-proxy.py \
  --expected-sha256 "<上一条命令输出的 64 位十六进制摘要>" \
  --evidence "$backup/caddy-evidence.json"
curl -fsS https://ai.7-sunday.com/Reduction/relay/healthz
~~~

`publish-proxy.py` 用当前 `Caddyfile.fragment` 替换仓库里的旧账户路由并加入 `/Reduction/relay/*` 反向代理，只允许改动这两类路径。验证数据库里只保留允许的手机凭证再摘要，不出现配对密钥或原始凭证：可选在写入一份手机允许记录后检查 `/var/lib/reduction-account/account.db` 不包含 32 字节配对密钥明文。

若服务没有通过健康检查或旧接口答复：停止服务，恢复备份的二进制、`/etc/reduction-account`、`account.db`、systemd 单元和 Caddy 配置，重新加载并启动，核对旧健康接口与桌面连接：

~~~sh
systemctl stop reduction-account.service
install -o root -g root -m 755 "$backup/account.bin.bak" /usr/local/libexec/reduction-account/account
rm -rf /etc/reduction-account
cp -a "$backup/etc-reduction-account.bak" /etc/reduction-account
cp -a "$backup/account.db.bak" /var/lib/reduction-account/account.db
cp -a "$backup/reduction-account.service.bak" /etc/systemd/system/reduction-account.service
cp -a "$backup/Caddyfile.bak" /etc/caddy/Caddyfile
systemctl daemon-reload
caddy validate --config /etc/caddy/Caddyfile
systemctl restart caddy
systemctl start reduction-account.service
curl -fsS http://127.0.0.1:18794/Reduction/account/healthz
~~~

### 3. 最后换手机并重新扫码

先在电脑上确认新桌面已连上服务器隧道（电脑日志无持续重连；手机健康检查能经转接到达电脑才说明隧道在线）。把新封存的 APK 覆盖安装到手机，保留原应用数据，不卸载：

~~~sh
adb install -r <新封存的 Reduction APK 路径>
~~~

启动后旧令牌、`cloud-pairing.v1`、`account-session.v1` 和旧电脑连接选择会被删除；打开「电脑连接」确认没有旧连接。旧版客户端连新服务器只会收到“版本过旧，请同时升级电脑、服务器和手机上的 Reduction”。

在手机的「电脑连接」扫描电脑生成的二维码；Tailscale 路由可用时先直连，否则走转接。验证：

- 手机显示个人库已同步，卡片目录与电脑一致；
- 电脑端「移除这台手机」后，手机上用旧连接发请求立刻被拒绝（提示配对已失效，服务器记录 401，电脑没有收到该请求）；
- 在电脑上放置一版新的 Android 更新文件（由发版安装阶段把新 APK、补丁和清单放进电脑更新目录），手机检查更新能读到已签名清单并校验安装包，顶部显示可以安装；
- 关闭再打开应用、重启电脑桌面后仍可用同一配对，不需要重新扫码。

若扫码失败，在电脑上重新生成连接码；若更新校验失败，检查电脑更新目录里的清单签名文件和安装包摘要是否来自同一版本。回退手机时恢复原 APK 和备份数据并不能绕过服务器版本检查，需电脑、服务器、手机三处一起按上面的备份回退到旧版本，然后重新扫码连接。
