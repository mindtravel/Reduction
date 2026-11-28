# 公开下载与发布事务

发布新版本时，手机和 Windows 继续使用原来的下载地址。发布器先将文件传到公开根目录之外的私有目录，核对完整文件后再让下载服务读取。所有公开制品的 GET 内容与封存摘要一致后，才切换渠道清单。中断后沿用同一候选和已经验证的传输进度。

Caddy 的固定入口由 [下载配置](../../services/account/deploy/Caddyfile.downloads) 提供。公开目录只保存发布文件，账户接口独立匹配。GET、HEAD 和 Range 读取相同文件。现有 `/Reduction/manifest.json`、`/Reduction/beta/manifest.json` 及其引用的文件名继续有效。

## 发布状态机

```mermaid
%%{init: {'state': {'rankSpacing': 100, 'nodeSpacing': 100}}}%%
stateDiagram-v2
    state "已封存候选" as Sealed
    state "公开制品已就位" as FilesReady
    state "完整公网摘要已核对" as PublicVerified
    state "渠道清单已切换" as Published
    state "最终回读完成" as Complete
    state "其他发布已切换" as Conflict
    state "候选校验拒绝" as Rejected
    [*] --> Sealed
    Sealed --> FilesReady: PUB01 制品就位
    Sealed --> Sealed: PUB02 上传中断<br/>PUB10 入口未就绪
    FilesReady --> PublicVerified: PUB03 公网摘要通过
    FilesReady --> FilesReady: PUB04 公网内容拒绝
    PublicVerified --> Published: PUB05 原子切换
    PublicVerified --> Conflict: PUB06 基线已变化
    Published --> Complete: PUB07 回读通过
    Published --> Published: PUB08 回读中断
    Sealed --> Rejected: PUB09 封存校验拒绝
    Complete --> [*]
    Conflict --> [*]
    Rejected --> [*]
```

| 边 | 可独立读取的证据 |
| --- | --- |
| PUB01 | 暂存目录位于公开根之外，两者设备号相同。最终制品完整且摘要匹配，原清单字节保持原值。 |
| PUB02 | 中断后保留已传部分。同事务恢复时复用匹配前缀，错误前缀重新传输。 |
| PUB03 | APK、补丁、Windows ZIP 和版本 metadata 均通过真实公网 GET 的完整长度与 SHA-256 校验。 |
| PUB04 | HTTP 错误、截断或同长度错误内容使发布失败，独立读取的清单仍为旧值。 |
| PUB05 | 渠道锁内确认旧摘要，再以同一文件系统的重命名切换，读者只会读到完整旧清单或完整新清单。 |
| PUB06 | 两个候选共享同一基线时仅一个能切换，失败方不能覆盖胜出清单。 |
| PUB07 | 完整回读摘要全部匹配，清单仍为本次封存值，才生成 `verified.json`。 |
| PUB08 | 切换后中断不会写回旧清单，重试读取现有清单并继续同候选回读。 |
| PUB09 | 封存内容、目的渠道或候选身份变化时，在上传前拒绝。 |
| PUB10 | 新 seal 绑定固定下载协议。入口检查失败时，上传次数为零，原清单与旧封存件保持原值。 |

## 路径与并发

新候选的 seal 保存 `downloadProtocol`。`promote` 先通过真实公网 GET 和 HEAD 检查渠道的 `downloads-contract.json`，入口未就绪时在上传和发布确认之前停止，并指出一次性路由部署入口。已有 seal 沿用原协议，不补写新字段。已经切换的事务继续原文件回读。

`REDUCTION_UPDATE_DIR` 保留历史制品和渠道清单。新制品进入同级 `<历史根>.published/Reduction/`，beta 使用其中的 `beta` 子目录。部署入口从空目录初始化这份公开目录，只写入下载协议描述。固定路由同时匹配文件名和该目录中的实际文件，未命中的请求继续经过原来的精确路由。部署后，历史目录中未获公开的文件仍不可访问。

新 seal 的 `publicRoot` 绑定公开目录。发布器核对真实文件服务返回的目录摘要，并在投影前核对历史同名文件与已公开同名文件的内容，拒绝更换同一 URL 的字节。渠道清单仍在原位置按原锁与 CAS 切换。私有暂存使用 `<历史根>.staging/<渠道>/.release-<事务身份>`，设备号不同或路径为符号链接时拒绝上传。

自定义公开根时，发布器的 `REDUCTION_UPDATE_PUBLIC_DIR` 与部署入口的 `--public-root` 使用同一绝对路径。候选封存后，该目的目录随 seal 固定。

原来位于渠道公开目录中的同事务 `.release-<身份>` 仅在目录内文件均属于该 seal 时，才在渠道锁内原子迁入私有目录，再按既有摘要和前缀验证恢复。未知文件保留原位，两个位置同时存在时拒绝混合两份状态。固定入口显式拒绝旧 `.release-*` URL，覆盖旧 APK 通配路由的读取范围。

制品文件名发布后保持不可变，渠道清单是可变指针。上传、恢复和切换沿用现有 seal、事务身份及渠道锁，CAS 比较实际旧清单摘要。旧制品继续保留，已有客户端和缓存中的旧清单仍能读取完整文件。

## 隔离验证

### 下载入口部署状态机

```mermaid
%%{init: {'state': {'rankSpacing': 100, 'nodeSpacing': 100}}}%%
stateDiagram-v2
    state "原配置运行中" as Original
    state "拟稿已校验" as Validated
    state "下载入口运行中" as Active
    [*] --> Original
    Original --> Validated: ROUTE01 校验拟稿
    Validated --> Validated: ROUTE02 回滚已确认
    Validated --> Active: ROUTE03 配置已生效
    Active --> Active: ROUTE04 配置未变<br/>ROUTE05 摘要冲突拒绝
```

ROUTE01 读取 Caddy 的实际适配结果并比较其他路由。ROUTE02 注入一次重载失败，独立读取磁盘配置和真实 HTTP 响应确认恢复。ROUTE03 读取运行中的 Caddy JSON 和下载字节。ROUTE04、ROUTE05 分别核对幂等执行和并发摘要冲突后原配置保持完整。

服务器部署时使用 [路由部署入口](../../services/account/deploy/release_downloads.py)。它读取同一份下载片段，按当前 Caddyfile 摘要检查并发修改，核对其余路由的适配结果，保存原配置和拟应用配置。默认只校验，加入 `--apply` 后原子替换配置并重载 Caddy；重载失败时核对当前状态并恢复原配置。

```sh
/usr/bin/python3.11 services/account/deploy/release_downloads.py \
  --config /etc/caddy/Caddyfile --site ai.7-sunday.com \
  --legacy-root /var/www/Reduction --public-root /var/www/Reduction.published --expected-sha256 <当前配置摘要> \
  --evidence <私有验收目录>
```

公开根由部署入口初始化并绑定当前配置，拒绝接管混合目录。所有父目录必须允许下载服务遍历，公开子目录使用 0755，文件使用 0644，私有暂存保留 0700。发布账号需能写入公开目录及私有暂存目录。Caddy 的读取范围由固定片段限定。配置部署完成后，新版本沿用这条入口，安装包和补丁的现有 URL 保持兼容。部署命令使用服务器已具备的 Python 3.11。

发布事务用例位于 [发布契约](../../dev/release/test_channel_promotion.py) 和 [渠道传输](../../dev/release/test_android_channels.py)。[真实下载路由集成](../../dev/release/test_release_downloads.py) 启动独立 Caddy，加载生产下载配置，仅替换临时根目录、监听地址和证书。随机版本、GET、HEAD、Range、旧 URL、私有目录、错误内容、并发 CAS 与恢复均由实际 HTTP 和文件状态判断。

通过 `REDUCTION_TEST_CADDY` 指定经过校验的 Caddy 二进制。CI 固定使用生产同版 Caddy 2.6.4，并在解包前校验 SHA-512。测试使用独立 Caddy 进程、临时 TLS CA 和目录，真实重载配置并验证回滚。

```sh
REDUCTION_TEST_CADDY=/absolute/path/to/caddy \
  python3 -m unittest discover -s dev/release -p 'test_*.py'
```

`REDUCTION_RELEASE_TEST_EVIDENCE` 保存状态边观察，`node dev/checks/dev/release/publication.mjs <观察.json>` 验证 PUB01–PUB10、ROUTE01–ROUTE05 全部边和错误观测反例。随机版本覆盖 stable 和 beta，超过 8 MiB 的制品会实际经过分块公网读取。同长度坏 ZIP、CAS 竞争、连接中断和部署重载失败均保留原失败判断。

新 Windows 候选的 Interactive 回执必须包含 `RELAY01`。仅供旧 Android 已上线事务恢复的 `local-windows-contracts` 回执继续按其原有九项检查核验。恢复还要求原 APK、回执摘要和已上线清单匹配，旧回执字节不会被重写或补充新检查。
