# 把旧下载入口迁入已批准的精确路径

旧下载入口曾根据文件名读取独立公开目录。迁移时，新发布确认窗口应同时列出要保留的旧文件、候选新文件和要退休的旧配置摘要。原历史封存、批准和验证回执保持原字节；未知文件不会因为位于公开目录就获得新的读取规则。

准备输入显式列出原配置快照、原下载片段和可信历史封存目录。发布模块核对原 seal、原 approved.json、verified.json、manifest 与实际制品字节，产生封存迁移计划。缺少原批准或与历史摘要不符时，不生成可执行计划。迁移计划属于同一新 seal 和当前原生批准，没有第二份授权账本。

## 迁移状态机

~~~mermaid
%%{init: {"layout":"elk","state":{"useMaxWidth":false,"nodeSpacing":80,"rankSpacing":80}}}%%
stateDiagram-v2
    state "历史输入" as Inputs
    state "计划已封存" as Bound
    state "原入口已校验" as Validated
    state "精确入口运行中" as Exact
    state "证据被拒绝" as Rejected
    state "配置或文件冲突" as Conflict
    [*] --> Inputs
    Inputs --> Bound: MIG01 核对原批准与历史字节
    Inputs --> Rejected: MIG02 缺少可信历史证据
    Bound --> Validated: MIG03 完整清单只读预检
    Bound --> Conflict: MIG04 未知文件或历史字节漂移
    Bound --> Conflict: MIG08 旧配置摘要漂移
    Bound --> Rejected: MIG09 缺少本次原生批准
    Validated --> Exact: MIG05 同批准退休旧规则并重载
    Validated --> Validated: MIG06 重载失败并确认回滚
    Exact --> Exact: MIG07 原事务只读重试
    Rejected --> [*]
    Conflict --> [*]
~~~

MIG01–02 读取原历史文件而非推测目录内容。MIG03–04 只扫描旧规则实际可能读取的名字，用于发现缺失证据；不把扫描结果转成授权。MIG05 在原代理锁和配置 CAS 下替换，实际核对账号及其他站点语义。MIG06 读取磁盘配置、运行中配置与旧 URL 确认回滚。MIG07 沿用当前同一批准与事务。MIG08–09 在配置变化前拒绝。

历史合法制品从其已批准位置核对，必要时复制到独立公开目录并以完整文件原子就位。旧 URL 的 GET、HEAD、Range 保持；私有暂存、未知文件和未封存文件没有新读取路径。无法判断的旧文件必须补充原证据，不能自动公开或静默丢掉。


## 准备与执行

输入文件明确指定原配置快照、原片段及历史封存目录：

~~~json
{
  "schema": 1,
  "config": "/private/migration/Caddyfile.before",
  "fragment": "/private/migration/Caddyfile.downloads.original",
  "historical": [
    "/private/channels/stable/1.0.140",
    "/private/channels/beta/1.0.150"
  ]
}
~~~

每个历史目录必须保留原 seal.json、approved.json、verified.json、manifest.json、对应 Windows metadata（如有）和原制品文件。准备阶段核对实际本地制品，再把原 JSON 字节、各自摘要、退休块与保留路径封入新 seal.migration。当前仅解释已核对 SHA-256 为 5dea6fb958a057696a55bf87fb3daa9c54f6a0a65026390b0ebeea511015e420 的原片段；未知片段会明确拒绝，不能用自行改写的旧配置假冒原证据。

~~~sh
dev/release/channels.sh prepare beta 1.0.151 --migrate-downloads /private/migration/request.json
dev/release/channels.sh promote beta 1.0.151 --migrate-downloads /private/migration/request.json
~~~

以上版本只是调用格式示例。正常版本分配、源码封存及 Android/Windows 验证仍由原流水线完成。准备时同时配置 REDUCTION_UPDATE_ROUTE_HELPER 和 REDUCTION_UPDATE_ROUTE_CONFIG_SHA256，摘要必须等于原配置快照。部署新候选内 route-tools 的六份冻结程序后，promote 先执行只读预览，再走原原生批准。完整保留路径与历史原字节在 review.json 中；窗口显示迁移计划、原片段、退休块摘要及历史数量。

服务器预检会读取旧规则可见的文件名并检查原字节。发现未被历史证明或候选声明覆盖的文件时，报出缺失证据的路径并停止；无需手工编辑 Caddy。历史文件需要从原目录进入投影时，只复制已证明的内容，完整写入、核对摘要并以原子链接就位。旧源文件、旧 seal 和旧批准保持原样。

配置验证确认只有声明的旧下载规则退休，账号与其他站点不变。重载失败按原事务回滚；重载已成功而答复丢失时，同一批准、同一 transaction 只读确认既有配置。旧版本五程序封存包仍可按原摘要读回已上线产物，缺少原批准会拒绝，不会补签或执行旧程序。

测试使用原片段字节和真实 Caddy HTTPS：保留旧 URL 的 GET/HEAD/Range，验证混合历史来源、私有路径、未知文件、文件与配置漂移、失败回滚和 lost-ACK 恢复。迁移观察由 dev/checks/dev/release/migration.mjs 核对 MIG01–MIG09。
