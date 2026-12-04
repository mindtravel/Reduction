# 公开下载与发布事务

发布新版本时，手机和 Windows 继续使用原来的下载地址。发布器先将文件传到公开根目录之外的私有目录，核对完整文件后再让下载服务读取。所有公开制品的 GET 内容与封存摘要一致后，才切换渠道清单。中断后沿用同一候选和已经验证的传输进度。

Caddy 的下载入口由 [发布路由](../../dev/release/public_routes.py) 从封存清单逐项生成。公开目录只保存发布文件，账户接口独立匹配。GET、HEAD 和 Range 读取相同文件。现有 `/Reduction/manifest.json`、`/Reduction/beta/manifest.json` 及其引用的文件名继续有效。

## 发布状态机

```mermaid
%%{init: {"layout":"elk","state":{"useMaxWidth":false,"nodeSpacing":80,"rankSpacing":80}}}%%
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
| PUB10 | 新 seal 绑定下载协议和精确产物声明。入口检查失败时，上传次数为零，原清单与旧封存件保持原值。 |

## 本地升级之后的版本号

只在本机安装过、尚未发布到公网的内测包也占用了它的 versionCode。准备下一版时，可显式传入最低号；发布器取公网号加一、本渠道已封存号加一和显式下限中的最大值，不把内部渠道的计数拿来替代已有公网渠道的版本序列。

例如手机已安装 1.0.152/code158，而公网仍为 1.0.151/code157，下一版使用以下入口。这里的 159 是已核实本机安装回执后选择的下限，不创建虚构的 code158 seal，也不改 version.properties 冒充这个约束。

~~~sh
dev/release/channels.sh prepare beta 1.0.153 --minimum-version-code 159 --candidate <已验收候选SHA>
dev/release/channels.sh promote beta 1.0.153 --minimum-version-code 159 --candidate <同一候选SHA>
~~~

下限必须是 1 到 2147483647 的十进制整数；省略时保留原分配规则。已经存在的 seal 不重新分配、也不改写任何制品：满足下限时复用原件，低于下限时拒绝本次请求，须使用新版本。PUB09 的候选校验拒绝同时覆盖这个保护；非法下限不开始构建或创建候选，已有封存拒绝后所有字节仍保持原样。test_channel_promotion.py 从实际 prepare 入口核对构建参数、最终清单、seal 和 Windows metadata，兼顾省略下限、非法输入、已有封存与更高预留。

## 路径与并发

新候选的 seal 保存 `downloadProtocol`、`publicRoot` 和 `publication`。`promote` 先通过真实公网 GET 和 HEAD 检查渠道的 `downloads-contract.json`，入口未就绪时在上传和发布确认之前停止，并指出一次性路由部署入口。已有 seal 沿用原协议，不补写新字段。已经切换的事务继续原文件回读。

`REDUCTION_UPDATE_DIR` 保留历史制品和渠道清单。新制品进入同级 `<历史根>.published/Reduction/`，beta 使用其中的 `beta` 子目录。部署入口从空目录初始化这份公开目录，只写入下载协议描述。精确路由同时匹配封存路径和该目录中的实际文件，未命中的请求继续经过原来的精确路由。部署后，历史目录中未获公开的文件仍不可访问。

新 seal 的 `publicRoot` 绑定公开目录。发布器核对真实文件服务返回的目录摘要，并在投影前核对历史同名文件与已公开同名文件的内容，拒绝更换同一 URL 的字节。渠道清单仍在原位置按原锁与 CAS 切换。私有暂存使用 `<历史根>.staging/<渠道>/.release-<事务身份>`，设备号不同或路径为符号链接时拒绝上传。

原来位于渠道公开目录中的同事务 `.release-<身份>` 仅在目录内文件均属于该 seal 时，才在渠道锁内原子迁入私有目录，再按既有摘要和前缀验证恢复。未知文件保留原位，两个位置同时存在时拒绝混合两份状态。拒绝规则显式拦截旧 `.release-*` URL，覆盖旧 APK 通配路由的读取范围。

制品文件名发布后保持不可变，渠道清单是可变指针。上传、恢复和切换沿用现有 seal、事务身份及渠道锁，CAS 比较实际旧清单摘要。旧制品继续保留，已有客户端和缓存中的旧清单仍能读取完整文件。

## 隔离验证

### 下载入口部署状态机

```mermaid
%%{init: {"layout":"elk","state":{"useMaxWidth":false,"nodeSpacing":80,"rankSpacing":80}}}%%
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

发布环境先设置 REDUCTION_UPDATE_ROUTE_HELPER 和 REDUCTION_UPDATE_ROUTE_CONFIG_SHA256。prepare 将六份路由程序按摘要存入 route-tools；把这份私有副本部署到 seal 声明的 helper 目录，逐一核对摘要。新封存件必须使用同版程序，不能套用当前工作树去解释旧批准。

只读预览可直接读取新 seal，不会获得初始化或配置写入权限：

~~~sh
"$REDUCTION_SANDBOX_PYTHON" /private/sealed-tools/publish-routes.py \
  --preview --evidence /private/route-preview < /private/candidate/seal.json
~~~

正常 promote 在用户确认前执行同样的只读预览。批准后，以原 seal、原 approved.json 和原 transaction 初始化投影及精确路由；公开文件未完整就位时不会接管其读取。随后上传、完整 GET/HEAD、摘要与原渠道 CAS 依次执行。无需另一份批准记录。没有 routeUpdate 的候选必须预先具有描述和精确路由，入口未就绪会在上传前停止。

公开根由部署入口初始化并绑定当前配置，拒绝接管混合目录。所有父目录必须允许下载服务遍历，公开子目录使用 0755，文件使用 0644，私有暂存保留 0700。发布账号需能写入公开目录及私有暂存目录。Caddy 的新读取范围由封存清单限定。后续版本按同一流程添加精确路径，安装包和补丁的现有 URL 保持兼容。部署命令使用环境契约中的 `REDUCTION_SANDBOX_PYTHON`；helper 与发布入口在同一主机时可缺省为当前解释器。

发布事务用例位于 [发布契约](../../dev/release/test_channel_promotion.py) 和 [渠道传输](../../dev/release/test_android_channels.py)。[真实下载路由集成](../../dev/release/test_release_downloads.py) 启动独立 Caddy，加载生产下载配置，仅替换临时根目录、监听地址和证书。随机版本、GET、HEAD、Range、旧 URL、私有目录、错误内容、并发 CAS 与恢复均由实际 HTTP 和文件状态判断。

通过 `REDUCTION_TEST_CADDY` 指定经过校验的 Caddy 二进制。Caddy 的版本和二进制摘要记录在测试环境证据中。测试使用独立 Caddy 进程、临时 TLS CA 和目录，真实重载配置并验证回滚。

```sh
REDUCTION_TEST_CADDY=/absolute/path/to/caddy \
  python3 -m unittest discover -s dev/release -p 'test_*.py'
```

`REDUCTION_RELEASE_TEST_EVIDENCE` 保存状态边观察，`node dev/checks/dev/release/publication.mjs <观察.json>` 验证 PUB01–PUB10、ROUTE01–ROUTE05 全部边和错误观测反例。随机版本覆盖 stable 和 beta，超过 8 MiB 的制品会实际经过分块公网读取。同长度坏 ZIP、CAS 竞争、连接中断和部署重载失败均保留原失败判断。

新 Windows 候选的 Interactive 回执必须包含 `RELAY01`。仅供旧 Android 已上线事务恢复的 `local-windows-contracts` 回执继续按其原有九项检查核验。恢复还要求原 APK、回执摘要和已上线清单匹配，旧回执字节不会被重写或补充新检查。


## 封存清单统一的公共投影

公共目录初始化、下载协议描述和投影路径属于 dev/release/public_projection.py。账号部署不再拥有下载规则。新 seal.publication 同时列出 APK、补丁、网页资源、Windows ZIP/metadata、下载协议描述和原位置的渠道清单；每一条读路由都来自这份清单。投影文件落在独立公开目录，manifest 仍在原目录按原锁 CAS。旧 URL、旧文件和旧批准字节保留。

路由程序尚未部署或配置预检失败时，在用户确认和上传前停止。已封存路由程序通过只读预检后，可以在同一原生批准内初始化空投影。初始化只创建清单声明的协议描述，并激活同一批准内的精确路由；文件完整就位后才接管读取，再完成公开 GET/HEAD 与摘要验证。没有路由变更权限时仍需现有协议描述和每个精确方法入口就绪。

混合目录、相邻目录权限不足、跨设备、符号链接、同 URL 不同字节和未知旧暂存文件均拒绝。暂存迁移只接受本 seal 的已知文件；并发基线改变时保留胜出指针。所有新路由配置动作复用通用代理适配器及原代理锁，不保留账号侧的固定下载片段作为第二套活动规则。

旧宽下载片段若已存在，使用 [封存迁移入口](release-migration.md) 的 --migrate-downloads 显式提交历史证据。准备阶段把保留路径和退休规则纳入同一新 seal；当前原生批准驱动迁移、回滚和重试。不提供迁移计划时继续拒绝并行启用两套规则，不扫描未知文件赋予公开权限。
