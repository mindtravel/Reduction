# Reduction 转接服务（目录名仍为 account）

这个 Go 服务现在只做手机与电脑之间的转接：核对连接码、登记被允许的手机、转发密封包和更新字节。它不再有账号、登录、会话、设备码或网页；服务器不知道配对密钥，也解不开任何内容。目录名保持 `services/account` 以免牵动全仓库路径。

## 构建

使用 Go 1.26.11。先运行测试，再构建 Linux amd64 静态程序。

~~~sh
GOTOOLCHAIN=go1.26.11 go test ./...
GOTOOLCHAIN=go1.26.11 CGO_ENABLED=0 GOOS=linux GOARCH=amd64 GOAMD64=v1 \
  go build -buildvcs=false -trimpath -o account .
~~~

## 启动

由服务账号运行程序。状态目录权限设为 `0700`，数据库文件权限设为 `0600`。服务只监听回环地址，HTTPS 反向代理保留 `/Reduction/account/` 前缀。

~~~sh
./account serve --db /var/lib/reduction-account/account.db \
  --listen 127.0.0.1:18794 --trust-proxy \
  --sync-config /etc/reduction-account/sync.json
~~~

`sync.json` 只描述电脑那条隧道：

~~~json
{"library": "2bc35c29-e3c1-4356-816f-f350c9cf6729", "port": 18782, "tokenFile": "/etc/reduction-account/relay.token"}
~~~

- `library`：电脑个人库标识，`pair/info` 原样返回，服务器按它区分允许的手机。
- `port`：电脑反向 SSH 隧道在服务器回环上打开的端口；服务把手机的请求转发到这里。
- `tokenFile`：与电脑隧道共享的口令文件（`relay.token`，64 位十六进制）。它只证明“这是那台电脑”，不参与内容加密。

旧数据库打开时会删除 `accounts`、`sessions`、`device-grants`、`pairing-tokens` 等账号桶，只保留 `relay-phones`。健康检查为 `GET /Reduction/account/healthz`（同样带协议头），返回 `{"status":"ok"}`。代理应关闭此前缀的请求内容记录和凭据记录。

## 协议

所有转接请求带 `X-Reduction-Relay: reduction-relay-v2`。缺少或版本不符返回 426 `{"error":"upgrade_required"}`。

| 请求 | 鉴权 | 结果 |
| --- | --- | --- |
| `GET /pair/info` | 无 | `{"library":"…","online":bool}`；`online` 表示电脑隧道是否可达 |
| `POST /pair/redeem` | 无 | 体 `{"join":"<base64 密封 JOIN 包>"}`；原样转给电脑，返回 `{"reply":<电脑的密封回执对象>}` |
| `POST /relay/allow` | `Authorization: Bearer <relay.token>` | 体 `{"phone":"…","credentialDigest":"<hex>"}`，登记允许的手机，返回 204 |
| `POST /relay/revoke` | `Authorization: Bearer <relay.token>` | 体 `{"phone":"…"}`，删除登记，返回 204；之后该手机的请求 401 |
| `GET /sync/health` | `Authorization: Bearer <credential hex>` | 转发到电脑，原样返回密封健康回复 |
| `POST /sync/{exchange,parts,control}` | 同上 | 密封包原样转发到电脑 |
| `GET /update/manifest` | 同上 | 已签名清单原样转发 |
| `GET /update/file?name=…` | 同上 | 可带 `Range`；流式转发，单次最多 8 MiB，不落盘 |

以上 API 路径都在 `/Reduction/account/api/` 下；`healthz` 在 `/Reduction/account/healthz`。反代仍把 `/Reduction/account/*` 转到本服务。

- `credential` 是电脑用配对密钥算出的 32 字节 HMAC，以小写十六进制传输；服务器只存 `SHA-256(credential)`（`credentialDigest`）。凭证没有有效期，`revoke` 立即删除摘要。服务器先按摘要拒绝未登记或已撤销的手机，再把手机原来的 `Authorization` 头原样转给电脑，由电脑重算 HMAC 再校验一次。
- 未登记的凭证返回 401 `{"error":"not_paired"}`；电脑隧道不在线返回 503 `{"error":"computer_offline"}`。连接码兑换沿用内存限流器。
- `update/file` 每次响应最多 8 MiB。超过上限时返回 206 和 `Content-Range`，手机按偏移继续请求；服务器用固定大小缓冲逐块读写，不把整份文件放进内存，也不写临时文件。读写超时按块续期，不设整次请求的总超时。

## 在服务器上换成新版

只列步骤，由你执行：

1. 备份 `/var/lib/reduction-account/account.db` 和 `/etc/reduction-account/`。
2. 停掉 `reduction-account.service`。
3. 用新二进制替换 `/usr/local/libexec/reduction-account/account`。
4. 更新 systemd 单元：`ExecStart` 去掉 `--origin`，保留 `--listen 127.0.0.1:18794`、`--db`、`--trust-proxy`、`--sync-config`。
5. 更新 `/etc/reduction-account/sync.json`：删除 `owner`，保留 `library`、`port`（18782）、`tokenFile`。不要换掉 `relay.token` 或反向隧道凭据。
6. `systemctl daemon-reload`，启动服务，带 `X-Reduction-Relay: reduction-relay-v2` 访问 `/Reduction/account/healthz` 确认返回 `{"status":"ok"}`。
7. 确认桌面后端和 `127.0.0.1:18782` 隧道在线，再升级电脑端、手机端并重新扫码。
