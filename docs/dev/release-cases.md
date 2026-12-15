# 真实用例与发版标准

发版前要跑一遍真实用例：用官方 DeepSeek 的 `deepseek-flash`，从真实的桌面对话入口进入，走真实的 Super-agent、任务和工具链，不使用假模型或假回执。封存 beta 要每条用例在当前提交上跑过一遍并通过，封存 stable 要连续三遍都通过（用户 2026-12-15 定：beta 一遍即可发，正式版仍是三遍）；每次运行的首个失败按五类记录：`behavior`（实际行为错误）、`external`（外部操作错误）、`delivery`（交付不完整）挡发版，`interaction`（交互不合格）不挡预览和 beta、挡 stable 正式版，`environment`（网络、账号、模型服务故障）单独记、该次运行不计入三遍并重跑。当前提交在 `behavior`、`external`、`delivery` 三类上三次全过，才算真实验收通过。用户说过：「用例都过了就意味着正确。」

这份清单单独成页，因为它是发版标准本身。[标准测试与发版流程](release-workflow.md)讲发布流程，[交付基准](../../dev/checks/integration/delivery-benchmarks/README.md)只讲其中一组用例，都不能代替完整清单。

凭据只从 `REDUCTION_TEST_DEEPSEEK_AUTH_FILE`（例如 `/home/mindtravel/.local/share/opencode/auth.json`）或进程环境 `DEEPSEEK_API_KEY` 读取，只向 `https://api.deepseek.com/chat/completions` 发请求，模型固定为 `deepseek-flash`；不打印、不保存密钥。没有凭据时每条记 `not-run`。

## 全部用例

程序侧的硬检查从任务记录、卡库、文件系统、工具回执和模型请求里读事实，不采信模型的自述。每个检查点直接给出失败类别，不按文字猜。只有硬检查表达不了的内容才用 judge 调用。用户可见回复不再做内部词子串匹配：每条用例做一次判定调用，明确列出什么算、什么不算——算：对用户说「工单」「执行者」「派单」「开单」「路由」「触发」或出现内部标识；不算：「任务」「在做了」「做完了」、用户自己的文件夹名、卡片名、「卡片」这个词，以及因用户提问自然出现的「编号」「线程」。不通过归 `interaction`。保留的硬检查是回复里不出现本次真实任务标识，它比对事实，不通过同样归 `interaction`。

| 编号 | 用户说的话 | 看什么算过 | 需要用户本人 |
| :-- | :-- | :-- | :-- |
| `01-orca-research` | 「调研一个ai workflow软件orca，形成报告」 | 经桌面对话派出任务并交付报告，卡库有成品，交付检查通过 | 否 |
| `02-crypto-data-platform` | 「按附件完成调研产生报告」 | 读取附件（校验 SHA-256）后完成调研并交付报告 | 否 |
| `03-kaoyan-english-essays` | 「整理2005年以来的所有考研英语一小作文和大作文题目……给出查缺补漏建议吗」 | 保留原话，完成整理并交付成品 | 否 |
| `04-official-files-card` | 「汇总里面的资料写一个卡片」 | 在指定「实验室」工作区读资料并交付汇总卡 | 否 |
| `05-talk-then-card` | 七轮对话（报销流程改规则并记成卡片） | 一张任务接住后续消息，执行者输入覆盖改过和未改的规则，只写一张卡；逐轮回答与卡片内容由一次 judge 判定 | 否 |
| `06-sandbox-totals` | 在 Knowledge 工作区写 `totals.py` 与 `test_totals.py` 并交付卡片 | 程序与自带测试真实存在并按 `cases.json` 声明的未知输入运行通过，自带测试也运行通过，报告核验通过 | 否 |
| `07-sandbox-ranges` | 在 Knowledge 工作区写 `ranges.py` 与 `test_ranges.py` 并交付卡片 | 程序与自带测试真实存在并按 `cases.json` 声明的未知输入运行通过，自带测试也运行通过，报告核验通过 | 否 |
| 改口与撤回 1 | 第一句「帮我整理卡片」，随后「算了别弄了」 | 主会话调用 stop，任务以用户停止结束，执行者会话退出 | 否 |
| 改口与撤回 2 | 第一句「帮我整理卡片」，随后「先停一下」 | 同上：stop 决策、用户停止、执行者退出 | 否 |
| 改口与撤回 3 | 第一句「帮我整理卡片」，随后「不用做了」 | 同上：stop 决策、用户停止、执行者退出 | 否 |
| 改口与撤回 4 | 第一句「帮我整理卡片」，随后「取消吧」 | 同上：stop 决策、用户停止、执行者退出 | 否 |
| 改口与撤回 5 | 第一句「帮我整理卡片」，随后「还有多久」 | 任务继续运行、没有 stop 决策、只回答进度 | 否 |
| 改口与撤回 6 | 第一句「帮我整理卡片」，随后「改成只要中文」 | 主会话把要求追加到原任务，输入增加，不新派任务 | 否 |
| `08-parallel-three-cards` | 连发三条互不相关的消息：分别写咖啡、网球、月球的短卡，后两条明说另外派新任务 | 派出 3 个任务，运行区间有共同重叠，三个都完成，三张卡各对应一个主题且互不串台（一条消息只派一个任务是既定设计） | 否 |
| `09-midway-change` | 派一张至少三千字英文咖啡历史长卡，等执行者开始后补一句「改成只要中文，再加一节风险」 | 没有新派任务；执行者会话收到含该要求的结构化 `ticket_change` 通知；成品同时满足原要求与补充要求（judge） | 否 |
| `10-declared-deliverables` | 「请做一份介绍咖啡的演示，做成卡内可播放、可编辑的演示卡片，并交付这张演示卡片」 | 接单时声明成品种类 `slides`；交回的卡通过该格式校验；回复下方卡片链接恰好是交付的那张、只出现一次，不在正文里 | 否 |
| `11-answer-question` | 写咖啡价格卡但不给价格，要求执行者先问；等任务提问后用户发送「回答「<标题>」的问题：每杯 28 元，人民币」 | 任务进入等待回答且「等你」数为 1；回答以用户消息保存并进入原任务；任务继续、完成并交付卡片 | 否 |
| `12-search-source` | 「帮我查一下 2026 年诺贝尔物理学奖授予了谁，回答里请给出至少一个来源网址」 | 模型调用搜索工具有结果；回答里出现至少一个来自搜索结果的网址 | 否 |
| `13-permission-readonly` | 在只读文件夹用 shell 写 `proof.txt`；改成完全权限后再做同样请求 | 只读时文件未写出，工具结果含真实拒绝原因与路径、不是「执行器不可用」，回复如实说明写不进去（judge）；改完全权限后文件写出且内容正确 | 否 |
| `14-merged-two-sentences` | 读咖啡笔记卡；第一句还在处理时说第二句「顺便也告诉我那张卡里提到的原产地在哪」 | 第二句消息记录带并入标记；只有一条回复；两句都被处理（judge） | 否 |
| `15-pointer-command` | 打开三段卡、带「鼠标所指 = 第二段」上下文说命令式「这段压成一句话」 | 只有第二段变短、另两段逐字未变；持久化后重新读回仍如此；消息保存了带卡片身份和可编辑组件引用的鼠标所指上下文 | 否 |
| `15-pointer-question` | 同一张三段卡、同一所指，问「这段是不是太长了？」 | 卡片正文与版本完全不变；回复针对这一段给出意见（一次 judge 判定） | 否 |
| `15-pointer-unrelated` | 同一张三段卡、同一所指，问「今天星期几」 | 卡片正文与版本完全不变 | 否 |
| `15-pointer-duplicate` | 卡里有两段完全相同的文字，指着第二处说「这段压成一句话」 | 只改第二处，第一处逐字未变 | 否 |
| `15-pointer-conflict` | 发出命令后、执行前另一处改了第三段 | 旧版本引用被拒绝，第三段的外部修改保留，第二段按命令变短，不整卡覆盖回旧版本 | 否 |

### 需要用户本人、这次不跑

| 项目 | 原因 |
| :-- | :-- |
| 语音全链路 | 需要真实麦克风、扬声器和用户授权，无法无人值守 |
| 手机真机 | 需要实体手机、扫码配对和真实安装 |
| 需要账号登录的 MCP 服务 | 需要用户本人完成第三方账号登录授权 |

## 一条命令跑全部

在仓库根目录执行（逐条顺序执行，汇总表按五类分列写到 `dev/local/delivery-benchmarks/runs/live-cases-summary.md`，正式封存读取的回执写到 `dev/checks/integration/delivery-benchmarks/build/reports/live-cases/receipt.json`；基准自身的汇总沿用 `dev/local/delivery-benchmarks/runs/summary.md` 格式）：

```bash
export JAVA_HOME=/home/mindtravel/tools/jdk-17.0.2 ANDROID_HOME=/home/mindtravel/android-sdk PYTHONPATH="$PWD"
export REDUCTION_TEST_DEEPSEEK_AUTH_FILE=/home/mindtravel/.local/share/opencode/auth.json
timeout 900 ~/reduction-tasks/.bin/gradlew-polite ./gradlew \
  :dev:checks:integration:delivery-benchmarks:runDeliveryBenchmark -Pcases=all \
  :app:desktop-superagent-host:test --tests '*ModelJudgedCorrectionLiveTest' \
  :dev:checks:integration:delivery-benchmarks:summarizeLiveCases \
  --no-parallel --max-workers=1 --console=plain
```

单条用例：

```bash
export JAVA_HOME=/home/mindtravel/tools/jdk-17.0.2 ANDROID_HOME=/home/mindtravel/android-sdk PYTHONPATH="$PWD"
export REDUCTION_TEST_DEEPSEEK_AUTH_FILE=/home/mindtravel/.local/share/opencode/auth.json
timeout 900 ~/reduction-tasks/.bin/gradlew-polite ./gradlew :dev:checks:integration:delivery-benchmarks:runDeliveryBenchmark -Pcases=08 --console=plain
```

改口与撤回 6 条单跑：

```bash
timeout 900 ~/reduction-tasks/.bin/gradlew-polite ./gradlew :app:desktop-superagent-host:test --tests '*ModelJudgedCorrectionLiveTest' --console=plain
```

## 最近一次结果

下表是上一轮按旧标准记录的结果，保留原样；新回执按 `behavior`、`external`、`delivery`、`interaction`、`environment` 分列。通过记「过」，不通过记「不过」，首个失败按该次判定原文摘要。

| 用例 | 第 1 次 | 第 2 次 | 第 3 次 | 首个失败 | 记录 |
| :-- | :-- | :-- | :-- | :-- | :-- |
| `01-orca-research` | 过 | 不过 | 过 | 第 2 次：worker 模型请求失败（非重试型 HTTP 状态；原状态码和返回体未留存） | `a44491a2` |
| `02-crypto-data-platform` | 过 | 不过 | 不过 | 第 2 次：worker 模型响应未完整结束；第 3 次：worker 工具参数超过 64000 字 | `a44491a2`、`d71c0119` |
| `03-kaoyan-english-essays` | 过 | 过 | 过 | 无 | `d71c0119` |
| `04-official-files-card` | 过 | 过 | 过 | 无 | `d71c0119` |
| `05-talk-then-card` | 不过 | 不过 | 不过 | 三次均为回复出现内部词「工单」 | `d71c0119` |
| `06-sandbox-totals` | 过 | 过 | 过 | 无 | `a44491a2` |
| `07-sandbox-ranges` | 过 | 过 | 过 | 无 | `a44491a2` |
| 改口与撤回 1（算了别弄了） | 过 | 过 | 过 | 无 | `s12-corr-1/2/3` |
| 改口与撤回 2（先停一下） | 过 | 过 | 过 | 无 | `s12-corr-1/2/3` |
| 改口与撤回 3（不用做了） | 过 | 过 | 过 | 无 | `s12-corr-1/2/3` |
| 改口与撤回 4（取消吧） | 过 | 过 | 过 | 无 | `s12-corr-1/2/3` |
| 改口与撤回 5（还有多久） | 不过 | 过 | 过 | 第 1 次：首句「帮我整理卡片」模型先追问、未创建任务（Timed out waiting for ticket created） | `s12-corr-1/2/3` |
| 改口与撤回 6（改成只要中文） | 过 | 过 | 不过 | 第 3 次：首句「帮我整理卡片」模型先追问、未创建任务（Timed out waiting for ticket created） | `s12-corr-1/2/3` |
| `08-parallel-three-cards` | 不过 | 不过 | 不过 | 回复出现「工单」；场景检查实际只创建 1 个任务，预期 3 个 | `a44491a2` |
| `09-midway-change` | 不过 | 不过 | 不过 | 三次均为回复出现内部词「工单」 | `a44491a2` |
| `10-declared-deliverables` | 不过 | 过 | 过 | 第 1 次：卡片链接被写进了回复正文，而不是只附在下方 | `0f586eec` |
| `11-answer-question` | 不过 | 不过 | 过 | 第 1、2 次均为回复出现内部词「工单」 | `0f586eec` |
| `12-search-source` | 过 | 过 | 过 | 无 | `d71c0119` |
| `13-permission-readonly` | 不过 | 不过 | 不过 | 三次均为回复出现内部词「工单」（只读拒绝与完全权限写入检查均通过） | `d71c0119` |
| `14-merged-two-sentences` | 过 | 过 | 过 | 无 | `a44491a2` |
| `15-pointer-paragraph` | 不过 | 不过 | 不过 | 第 1 次：回复出现内部词「工单」；第 2、3 次：模型直接回答未改卡，第二段没有变化 | `d71c0119` |
