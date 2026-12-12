# 发布产物、公开路由与配置事务

发布一个内测版本时，发布窗口列出的 APK、补丁、Windows ZIP 和版本说明，应当都能从同一渠道读取。发布器从这份封存清单生成准确的 GET、HEAD 路径；缺一条路由时，不能把“文件已上传”当成发布成功。下载路径不开放目录通配、HTTP 写入或账号接口。

发布层拥有渠道、版本、产物名称、摘要、大小、公开路径及恢复规则。账号部署只管理账号服务和账号路由。通用代理配置适配器只负责配置锁、预检摘要比较、配置验证、原子替换、重载核对和回滚，不解释版本或决定哪些文件可以公开。

## 一份批准输入

新封存件的 publication 字段同时列出渠道清单指针和不可变产物。它从实际 manifest、Windows metadata 与文件摘要生成。上传、完整公网回读和精确路由都读取同一字段，并重新从实际文件推导后逐项比较。路由程序与通用适配器也按摘要封存。已有 approved.json 的 review 必须完整等于 seal，事务身份和当前桌面用户确认沿用原发布流程；路由证据是执行观察，不是新的授权账本。

stable 和 beta 使用各自清单 URL 的目录作为公开前缀。一个渠道的路由不得包含另一渠道、任意查询参数、路径穿越、通配符或未列入该封存件的文件。已有旧版本路径保留，但其 GET、HEAD、文件根目录和路径处理方式必须仍属于发布层识别的精确规则。

## 路由事务状态机

```mermaid
%%{init: {"layout":"elk","state":{"useMaxWidth":false,"nodeSpacing":80,"rankSpacing":80}}}%%
stateDiagram-v2
    state "原封存与批准" as Sealed
    state "已核对本次输入" as Reviewed
    state "精确增量已验证" as Validated
    state "公开路由可读取" as Ready
    state "已恢复原配置" as RolledBack
    state "输入被拒绝" as Rejected
    state "配置冲突" as Conflict
    state "旧封存只读解释" as Historical
    [*] --> Sealed
    Sealed --> Reviewed: RTE01 核对封存清单与原批准
    Sealed --> Rejected: RTE02 拒绝产物或批准漂移
    Reviewed --> Ready: RTE03 已有精确路由
    Reviewed --> Validated: RTE04 缺路由并验证精确增量
    Reviewed --> Conflict: RTE05 预检或活动配置变化
    Reviewed --> Rejected: RTE06 缺少本次批准的路由程序
    Reviewed --> Rejected: RTE13 拒绝无效或越界配置
    Validated --> Ready: RTE07 原子替换并确认重载
    Validated --> RolledBack: RTE08 重载失败并恢复原配置
    Validated --> Conflict: RTE09 失败时保留并发编辑
    Ready --> Ready: RTE10 同事务丢失答复后只读重试
    RolledBack --> Validated: RTE11 同一输入重新验证
    Sealed --> Historical: RTE12 旧封存不执行旧路由工具
    Historical --> [*]
    Rejected --> [*]
    Conflict --> [*]
```

| 边 | 必须读取的实际证据 |
| --- | --- |
| RTE01–RTE02 | 实际 manifest、各产物和批准文件逐项对应；改文件字节、路径、渠道、事务或 review 均在配置写入前拒绝。 |
| RTE03–RTE04 | 已有路径原样保留；新增路径恰好等于本次产物清单，方法只有 GET、HEAD，账号及其他站点适配后的语义不变。 |
| RTE05–RTE06 | 磁盘或活动配置漂移、缺少批准的工具 pin 时，配置和原渠道指针字节不变。 |
| RTE07 | 实际文件原子替换、重载成功，活动配置等于本次验证过的配置。 |
| RTE08–RTE09 | 重载失败且没有外部编辑时恢复旧字节与旧活动配置；出现外部编辑时保留外部版本，明确报告回滚未完成。 |
| RTE10–RTE11 | 同事务重试读取自己的原预检证据；重复调用不再写配置，回滚后的重试仍使用同一份输入。 |
| RTE13 | 配置语法失败或适配后的非目标路由改变时，原配置字节和活动配置保持不变。 |
| RTE12 | 旧 seal、helper 摘要和批准仅按原字节解释；新入口不执行账号部署里的旧 sidecar 命令，也不补写旧封存。 |

## 历史兼容与运行入口

已有 manifest 的字段和 URL 不变。历史 seal 缺少新 publication 声明时，可按原有字段读取和核对历史产物；旧 metadataRoute 不授予新入口改代理配置的权限。需要旧冻结发布器的未完成事务，应由原版本工具恢复，不能通过修改旧 JSON 使它伪装成新封存。

新路由程序属于 dev/release，通用配置适配器属于 dev/deploy，账号入口保留在 services/account/deploy。所有配置写入继续使用既有代理配置锁，发布上传和指针切换继续使用渠道锁及原事务身份。配置回滚不回滚已完成的渠道指针；公开文件与清单的发布状态仍由 [PUB 状态机](release-downloads.md#发布状态机) 描述。

Python 测试使用临时配置文件、私有证据目录和受控配置后端，不访问生产代理或发布状态。状态观察交给通用 documented-machine 校验，并保留错误状态和缺边负例。

新候选准备只执行冻结源码中的 dev/release/android_publish.py 和 dev/release/run-windows-candidate.ps1；缺失时明确拒绝，不回落到 tools/release。旧布局的解释器仅供历史读取，不能因此获得新发布的执行入口。

## 隔离实现的回归记录

RTE11 → RTE08：同一输入第一次重载失败并回滚后，第二次遇到不同的重载错误。预期两次均报告已回滚并保留各自观察；实现初稿使用固定失败文件名，第二次误报“Configuration evidence changed”。现在以观察内容摘要命名失败证据，原证据不覆盖，也不增加批准记录。回归为 test_release_boundary.ReleaseBoundary.test_different_reload_failures_keep_both_observations，继续核对两次旧配置读回和第三次成功后的原失败证据。

## 准备与恢复配置

准备新封存件时，发布环境使用 REDUCTION_UPDATE_ROUTE_HELPER 指向私有目录中的 publish-routes.py，使用 REDUCTION_UPDATE_ROUTE_CONFIG_SHA256 记录已复核的代理配置摘要。两者同时配置，stable 与 beta 使用同一接口。旧的 stable-only 环境变量不再是活动路由入口。

prepare 在 seal.publication 中记录精确路径，在 seal.routeUpdate 中绑定配置摘要和六个程序摘要，并保留 route-tools 目录中的冻结程序副本。部署程序时只复制这份私有副本到声明的工具目录并逐个核对摘要；不能用当前工作树脚本替换旧封存引用的程序。程序包不会作为公开下载产物上传。

promote 沿用原生窗口和 approved.json。上传前，有 routeUpdate 时以原 seal、原 approval 和事务身份执行只读配置预检；没有配置变更权限时，各精确路径必须通过 OPTIONS 能力检查。投影初始化和精确路由使用同一批准，完整文件就位后才接管读取，渠道提交前再核对全部输入。随后核对真正的公开 GET 内容及摘要，最后才以原渠道 CAS 切换清单。OPTIONS 的 405 只表示拒绝写方法，不能代替 GET 或 HEAD 的 200，也不能代替完整下载验证。

账号部署仍使用 services/account/deploy/publish-proxy.py、Caddyfile.fragment 和同版 proxy_config.py。在源码树运行时适配器来自 dev/deploy；独立部署时将适配器放在账号入口旁。账号入口只支持账号健康检查、配置预检和账号路由事务，没有版本或 sidecar 参数。

缺少程序、摘要漂移、预检配置变化或活动配置不一致时，不扩展批准范围。旧 seal、旧 approval 和旧程序保持原样；需要新的配置基线时准备新的封存件并走原批准流程。

旧投影 seal 没有 publication 时，协议描述原本属于部署基础设施，不能追补为其封存产物。test_old_projected_seal_keeps_its_original_bytes_and_artifact_set 曾在描述文件缺失处实际失败；现在按原产物集合只读回验，并核对旧 seal/approval 原字节、零上传和不新增描述文件。

旧宽下载规则的受控退休由 [发布迁移](release-migration.md) 说明。迁移计划、原历史证据及保留路径绑定当前同一封存和批准，通用代理适配器继续只处理配置事务。
