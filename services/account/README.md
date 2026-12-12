# Reduction 账号服务

网页用用户名和密码登录。手机和电脑可以通过系统浏览器授权各自的 Reduction 会话。退出结束当前会话。

## 构建

使用 Go 1.26.11。先运行测试，再构建 Linux amd64 静态程序。

~~~sh
GOTOOLCHAIN=go1.26.11 go test ./...
GOTOOLCHAIN=go1.26.11 CGO_ENABLED=0 GOOS=linux GOARCH=amd64 GOAMD64=v1 \
  go build -buildvcs=false -trimpath -o account .
~~~

## 启动与签发

由服务账号运行程序。状态目录权限设为 `0700`，数据库文件权限设为 `0600`。

~~~sh
./account serve --db /var/lib/reduction-account/account.db \
  --listen 127.0.0.1:18794 --origin https://ai.7-sunday.com
~~~

HTTPS 反向代理保留 `/Reduction/account/` 路径。代理用真实远端地址覆盖 `X-Real-IP` 时，可给服务加上 `--trust-proxy`。健康检查为 `GET /Reduction/account/healthz`。代理应关闭此前缀的请求内容记录和凭据记录。兼容同步只有在提供管理员预置的 `--sync-config` 时启用。启用后 `/api/pair/info` 和 `/api/pair/redeem` 才可用；手机只向云端提交密封 JOIN 包，电脑验证连接码后才签发中继令牌，不要求账户登录。

管理员在本地以服务账号签发一次性邀请。账号服务在每次短事务后释放数据库锁，签发可以在线进行。文件锁竞争超过两秒时命令会退出并报告错误。

~~~sh
./account issue-enrollment --db /var/lib/reduction-account/account.db \
  --origin https://ai.7-sunday.com --username example --ttl 15m
~~~

命令只向标准输出返回一条带 fragment 的激活 URL。请私下交付，用户在 HTTPS 页面自行设置密码。有效期可以设为一分钟至一小时。同一用户名再次签发会作废尚未兑换的旧链接。重新打开原始链接可继续填写尚未提交的激活表单。

## 原生客户端协议

以下路径均在 `/Reduction/account` 下，提交请求使用 JSON。

| 请求 | 输入 | 结果 |
| --- | --- | --- |
| `POST /api/device/start` | `{"client":"android"}` 或 `{"client":"desktop"}` | `device_code`、`user_code`、`verification_uri`、`verification_uri_complete`、`expires_in`、`interval` |
| `POST /api/device/token` | `{"device_code":"…"}` | 等待批准返回 202。过快轮询返回 429 和 `Retry-After`。成功返回 `access_token`、`token_type`、`expires_in` 和 `account`。已过期或已使用返回 400 |
| `GET /api/session` | `Authorization: Bearer …` | `{"account":{"id":"…","username":"…"}}`。会话失效返回 401 |
| `POST /api/logout` | `Authorization: Bearer …` | 撤销本次会话，返回 204 |
| `GET /api/pair/info` | 无 | 返回配置电脑的 `library`，不签发令牌；用于在本地构造密封 JOIN 包 |
| `POST /api/pair/redeem` | `{"packet":<密封 JOIN 对象>}` | 把密封包转发给电脑；电脑验证连接码成功后才返回中继令牌、`expires_in`、`library` 和电脑的密封回执；不需要账户会话 |

客户端在系统浏览器打开 `verification_uri_complete`。用户核对设备上的短码并明确批准，应用轮询取得自己的会话。设备码有效五分钟，轮询间隔三秒。原生会话有效三十天，网页会话有效十二小时。

网页会话使用此路径的 Secure、HttpOnly、SameSite=Strict cookie，浏览器写操作核对同源 Origin。账号库保存稳定账号 ID、带盐和固定参数的 Argon2id 记录，以及会话和邀请摘要。

