# 提示词协作

提示词由用户在 Reduction「卡片 → 提示词」中定稿。Agent 只写新提示词的初稿。对已有正式提示词有建议时，把建议放在「提示词/草稿」的新卡里，由用户挑选和调整。保留已有草稿中的用户编辑。工具测试使用隔离卡库。

# README 协作

根目录的 README.md 和 README.en.md 由用户在 GitHub 上定稿。同步或发布前核对上游默认分支的最新版本，沿用用户的文字、结构和排版。只有用户明确指定修改内容时，才改写对应部分。

# 测试与发版

测试与发版统一遵循[标准测试与发版流程](docs/dev/release-workflow.md)。执行 Agent 复用 `dev/release/release.sh` 的固定阶段入口；`ship CHANNEL VERSION` 自动把内部候选传给准备阶段，手工逐阶段执行时准备和安装必须显式指定同一候选摘要。日常执行不另写发布包装脚本。验证、封存和本机安装按各自实际回执汇报，`install` 成功后把手机文件放进电脑的更新目录；失败恢复沿用原候选与阶段，不临时跳过门禁。

发布期间 `release.sh` 在 `$ROOT/.git/reduction-release.lock` 上持有排它锁，源码树冻结；同一时间只能有一个发布阶段运行。`dev/build/bootstrap-dev.sh` 用 `git config core.hooksPath .githooks` 安装仓库钩子，`.githooks/pre-commit` 与 `.githooks/pre-push` 在锁被持有时拒绝提交或推送。

真实联网模型验收统一使用官方 DeepSeek 的 `deepseek-flash`。验收进程优先读取 `REDUCTION_TEST_DEEPSEEK_AUTH_FILE` 显式指定的 OpenCode 文件中 `deepseek` 的 `api` 凭据，也可接受进程环境的 `DEEPSEEK_API_KEY`。仅向 `https://api.deepseek.com/chat/completions` 发送真实请求。通过的回执作为发版证据保存；缺少凭据只表示这次观察没有运行，记录 `liveAcceptance: "not-run"`，不阻塞确定性发布门禁。离线回归用隔离夹具验证各提供方的协议、失败处理和资源释放。正式任务与回执见[测试与发版流程](docs/dev/release-workflow.md)。

# 容易回退的工程行为

测试随被测模块一起演化。模块已有的 `src/test`、`androidTest` 和语言约定测试保留就近；集中脚本按主目录和模块归入 `dev/checks/<主目录>/<模块>/`。跨模块旅程放 `integration`，通用框架与隔离夹具放 `support`，样例和视觉基准随所属模块。模块移动、拆分或删除时，同步测试、聚合入口、缓存输入、源码归档规则和文档链接；历史验收记录保留原样。执行 `npm run test:layout --prefix dev/checks` 核对归属和仓库定位。参见 [测试目录约定](docs/dev/checks/test-layout.md)。

改动发布、录音、同步或持久化前，先查 [工程行为约定](docs/overview/engineering-contracts.md) 里的生产入口和回归用例。遇到同一问题从另一个入口重现，把新入口加入同一组行为测试；测试同时核对返回值、持久化结果或进程是否真正退出。

新增或改变有状态的交互、工具调用或工单流程时，先在项目文档设计状态机：写出初态、事件、每条边的稳定编号、成功和失败去向，以及能区分这些结果的实际证据。把正常操作和关键反例接到[通用状态机测试套件](dev/checks/support/model/README.md)，再按图实现。测试从实际界面、模型请求、宿主回执或存储读取结果。

调试时先把复现定位到第一条偏离的边，在缺陷记录和失败信息中写明文档、边编号、预期与实际。图已写明预期时，为该边补复现并修实现；图漏了情形或产品行为改变时，先改图和示例，再改对应测试与实现。参见[聊天输入框](docs/plugin/standard/chat/chat-composer.md)、[Assistant 工具轮次](docs/plugin/harness/harness-loop-contract.md#assistant-工具轮次状态机)和[工单生命周期](docs/overview/agent-workflow.md)。

# 设计文档的讲解

新增设计或补充讲解时，把白话说明写进对应文档。开头用实际操作说明用户会遇到什么、系统会怎样处理。有跨端或分支流程时用短图说明。术语、实现约定和验收放在后面。参见 [卡片管理设计](docs/data/storage/card-management.md)。

画一组流程图时，先用总图说明核心关系，再用子图各讲一件事。把最常走的路径画成大字、粗实线，完成的状态用深色突出。失败、重试或另一种走法用小一些的字和细虚线。会改变结果的分岔留在图里，格式清单和平台细节放在图下。参见 [CARD 总图和子图](plugin/standard/cards/format/process-states.md)。

项目文档用 Markdown，图用 Mermaid，按源码模块归档。Docusaurus 负责网页目录和显示，行为测试从仓库原稿读取可执行的状态图。文档检查包含构建、链接、章节锚点和浏览器渲染。[网页预览与检查](docs/README.md#检查文档)

# 表单控件视觉约定

修改下拉框、输入框、文本域或新增皮肤时，先读 [表单控件视觉规范](docs/plugin/skin/form-controls.md)。沿用用户已确认的实线边框、纯色背景和贴边单圈焦点；皮肤可以调整配色，控件内部不加装饰竖线或纹理。规则调整须同步规范、皮肤生成校验与真实浏览器回归，不以替换截图或放宽断言消除漂移失败。
