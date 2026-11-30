# Reduction 精简实现与验收

更新日期：2026 年 11 月 26 日。状态：本轮实现已完成，冻结候选已通过统一回归与同包验收。

本轮删除旧运行路径，调用方和测试同时切换当前接口。已有用户资料不在此次源码工作中改写；发现旧结构时明确拒绝，不自动转换、双写或回退到旧实现。当前生效的工程行为见 [工程行为约定](../../overview/engineering-contracts.md)。

相比最初提案，设置复用现有个人库的本机元数据事务，继续使用当前 schema 3；没有新增 schema 4、第二个设置数据库或三张重复的设置表。错误使用明确失败返回，不能以默认值掩盖读取失败。

## 唯一权威与完成边界

| 领域 | 当前实现 | 完成条件 |
| --- | --- | --- |
| 个人资料 | PersonalStore 当前 SQLite 结构 | 卡片、消息、附件及删除记录在同一事务提交 |
| 任务账本 | AgentRuns 与 RunLedgerDatabase | SQLite 提交成功；JSON 仅允许显式诊断导出 |
| 设置 | LibrarySettings | portable 偏好与本机密文在同一 SQLite 事务提交 |
| 录音 | CaptureCoordinator | 资源实际释放；识别另有独立提交决定 |
| Windows 程序 | 预编译包与封存清单 | 安装字节与期望摘要一致 |
| Windows 安装 | install-package 与 installation.json | 候选和入口验证成功后最后提交收据 |
| 皮肤控件 | 各 skin.json 的 controls | 构建时校验并生成统一 field 变量，公共组件只消费变量 |

## 已删除的重复运行路径

- LocalCardTool 旧编辑器和 CardFileCommit 旧文件写事务；当前卡片入口使用同一仓库。
- 卡片、待办、历史、外观的在线旧文件导入，以及提示词旧名映射和旧默认内容自动改写。
- AgentRuns 的 JSON-only 存储、自动导入、强制镜像、镜像失败重试；回放读取 SQLite。
- 派单旧平铺参数、字符串执行号、从 result 路径猜测输出权限等兼容分支。
- Conversation 与 HistoryRepository 之间的整表 JSON 编码再解析；内部使用 Entry/Snapshot。
- settings.json 和 SharedPreferences 中完整 AppSettings 的重复持久化，以及个人库覆盖宿主副本的逻辑。
- 外观 localStorage 反向导入、插件选择的第二份本机存储、无主机身份的 SSH pin 回退及旧手机辅助凭据迁移。
- 旧 /pet/talk、/asr 与三个桌面录音桥接方法；正式调用方统一新协议，不留转发别名。
- Windows 裸安装入口、安装时 C# 编译及输入摘要缓存、WSL 内的 Windows 安装分支、独立快捷方式删除入口。
- Windows 运行配置的旧名称猜测和现有 EXE 摘要自登记；版本默认值统一到 dev/release/version.properties。

真实历史证据、卡片改名前路径身份和不同平台的设备适配继续保留。它们承担当前业务职责，不是旧格式兼容路径。旧 Chief 数据转换放在独立维护工具中，只操作经过验证的副本。

## 设置与历史

LibrarySettings 将助手名、角色模型选择、提示词选择和既有可同步偏好保存到个人偏好。API 地址、密钥、主机及本机授权等设备字段以 AES GCM 认证密文保存到 `settings.device.v1` 本机元数据；portable 字段不再重复出现在这份设备内容里。

Android 使用 Keystore 密钥；Windows 使用当前用户 DPAPI 保护本机 AES 密钥；其他桌面宿主使用权限受限的密钥文件。密钥缺失或密文损坏时拒绝读取，不创建新密钥覆盖原密文。

设置表单必须提供 original 和 settings。事务内重新读取当前值，未修改的字段跟随当前值，冲突修改明确拒绝。运行时环境覆盖不随未改动的表单字段写入数据库。保存后的通知失败不能改报数据库未保存。

对话内部以类型化 Entry/Snapshot 保存，JSON 留在 Web 通信及少量设备元数据编码边界。消息公开内容与本机模型路由、重试信息保持分开。语音提交需要正文与附件共同参与的幂等判定，不能把同一提交 ID 配上不同内容重新执行。

## 录音与桌宠

capture/v2 通过 owner、后端 epoch、令牌和命令序号管理会话。客户端每秒续租；后端以单调时钟判定五秒失联。取消先到时，迟到 Begin、上传或 Commit 不得恢复录音或触发识别。提交先成立后，取消返回已提交，不能谎报取消成功。

HostMicrophone 持有真实子进程句柄，关闭 stdin 后等待退出，必要时终止并核对。无法确认释放就保留故障占用。BrowserStream 由页面停止 tracks 和 AudioContext，后端只承诺逻辑会话、票据及提交权失效；不能宣称可以强关被操作系统挂起的浏览器设备。

页面识别文本继续进入原消息编辑器提交链，图片和 Markdown 附件一起提交。普通关窗收起桌宠；主动退出通过独立控制线程关闭 owner。即使普通 ThreadPool 堵塞也要完成清理；退出打断尚未提交的 PrepareSend，不能在用户点击退出后补交这段音频。

原生壳显式接收 installation-id、pet-data 和 global-keys，不再根据 EXE 目录猜测主实例、数据位置或快捷键授权。同一安装只保留一个壳和一个托盘图标。

## Windows 安装与发布边界

构建端编译 EXE 和 WebView2 依赖，封存包清单。安装端只验证并复制完整字节，离线且没有编译器也能安装。

install-package 是唯一安装状态写入入口。新 installation.json 保存 schema 2、稳定安装身份、程序版本、数据路径和快捷方式选择。程序文件、桌面入口、自启入口和收据纳入同一恢复日志；收据最后提交。

提交前失败，先确认候选退出，再恢复原文件和资料快照。候选拒绝退出时保留待恢复状态，不强行覆盖。收据已提交而日志清理中断时继续清理，不能误回滚已经成功的新版本。当前个人库使用一致性备份和候选期资料封存；旧 schema 拒绝直接安装，不自动升级。

首次安装有明确桌面和登录自启选择；后续保留禁用或删除自启入口的决定。快捷方式目标和参数必须读回核验，同名入口属于其他程序时拒绝覆盖。

Windows 同包验收使用 Package 和 Interactive 两个套件，汇总时核对 ZIP、清单、源码指纹和发布身份完全相同。原生交互套件需要 Explorer，缺能力不能记为通过。双渠道发布由同仓库的独立发布工作维护，必须消费相同候选的验证证据；本轮不执行对外发布或真实安装切换。

## 皮肤控件

各皮肤的 controls 声明集中定义字段底色、文字、边框、箭头、焦点、禁用状态与几何样式。构建器检查完整性、合法值及必要的可读对比，再生成 CSS 变量。公共 select 和文本控件统一消费这些语义变量，不为单个摄像头选框写特例。

原生 select 保持键盘操作和可访问性。闭合控件及浏览器允许样式化的选项使用皮肤定义；系统负责的弹出层不能用普通 DOM 截图宣称完全定制。正式皮肤和内部皮肤均需检查，产品文案保持原样。

## 验收入口

| 范围 | 命令或测试 |
| --- | --- |
| Android 与共享模块 | `./gradlew :verifyRelease :platform:android:testDebugUnitTest` |
| 桌面生产契约 | `./gradlew :platform:windows:runLedgerStorageContract` |
| 当前桌面分发 | `./gradlew :platform:windows:installDist` |
| 网页类型与行为 | `node dev/build/activity-view/check.mjs` |
| Windows 同包安装和交互 | `dev/checks/platform/windows/windows-contracts.ps1 -Package <ZIP> -EvidenceDir <隔离目录> -Suite All` |
| 原生录音控制 | `dev/checks/platform/windows/pet-capture.ps1 -ShellDirectory <已编译壳目录>` |
| 发布及源码封存工具 | `python3 -m unittest discover -s dev/release -p 'test_*.py'` |
| 旧 Chief 副本转换 | `dev/maintenance` 中的转换器及其隔离测试 |

重点断言实际结果：数据库全部提交或全部回滚；旧输入原件未变；同一请求不重复执行；真实录音子进程退出；迟到上传不提交；图片和 Markdown 原件保留；托盘注册、恢复和退出正确；安装失败后程序、入口和收据属于同一代；控件在不同皮肤下没有系统默认白框或不可读状态。

源码基线及隔离证据记录在 `D:/Reduction-review/2026-11-25/simplify-d1a10adf80b841229bcbd3bac1590a2a`。最终净行数须把新增文件计算在内，并将生产代码、测试、构建工具和皮肤样式分别统计；不能把迁出运行时等同于全仓删除。

验收范围：Windows 冻结候选的源码指纹为 5ad98e195a36b25164b977e0edd17df63bbeb6426406523b9eb42c2c9bb5ba9b，ZIP SHA256 为 7f0702b706e939a04000e0eeae605eeb501fb5fc3150c1f4c1ec0d767a3d6cb0。完整回执见上述证据目录的 windows-final/evidence/acceptance.json。该回执不覆盖其他聊天在封包后继续修改的 ChiefOffice.kt、StaffDeliveries.kt 和 WorkspaceNodeFinalReply.kt；本轮没有切换用户现有安装。
