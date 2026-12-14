# Reduction 转接服务

服务器只做一件小事：核对连接码、登记允许的手机凭证摘要、把手机和电脑之间的密文转发过去，并转发手机取的更新字节。它不保存配对密钥，不解密内容，也没有账号、登录、网页或密码算法。

## 构建

使用 Go 1.26.11。先运行测试，再构建 Linux amd64 静态程序。

~~~sh
GOTOOLCHAIN=go1.26.11 go test ./...
GOTOOLCHAIN=go1.26.11 CGO_ENABLED=0 GOOS=linux GOARCH=amd64 GOAMD64=v1 \
  go build -buildvcs=false -trimpath -o account .
~~~

## 启动

由服务账号运行程序。状态目录权限设为 `0700`，数据库文件权限设为 `0600`。配置文件 `sync.json` 只保存个人库标识和桌面凭据文件路径（字段 `library`、`tokenFile`）；凭据文件权限只允许服务读取。

~~~sh
./account serve --db /var/lib/reduction-account/account.db \
  --listen 127.0.0.1:18794 --sync-config /etc/reduction-account/sync.json
~~~

HTTPS 反向代理保留 `/Reduction/relay/` 路径（旧 `/Reduction/account/` 路径返回明确的“版本过旧”答复）。健康检查为 `GET /Reduction/relay/healthz`。桌面通过同一路径下的 `/Reduction/relay/desktop/tunnel` 保持一条出站 WebSocket 隧道；连接码配对信息、兑换连接码、同步的加入/交换/分片/控制、更新的清单/文件和撤销都经这条隧道转发。存储只保留允许的手机及其凭证再摘要；撤销删除对应摘要。
