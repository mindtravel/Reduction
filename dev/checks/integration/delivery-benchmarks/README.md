# 桌面 SuperAgent 交付基准

衡量核心目标：桌面端 SuperAgent 能否稳定把一个真实请求做成交付。三个用例都走真实入口与真实模型（`deepseek-flash`），不使用夹具。

| 用例 | 档位 | 输入 |
| :-- | :-- | :-- |
| `01-orca-research` | 小 | 单句提示词 |
| `02-crypto-data-platform` | 大 | 只发一份需求文档，不附提示词 |
| `03-kaoyan-english-essays` | 大 | 单句提示词，原文保留错字 |
| `04-official-files-card` | 大 | 工作区快照（482 个文件），单句提示词 |

- **小迭代**：只跑 `01`。
- **大迭代**：四个全跑。

## 两组检查，分开调用

一条链出问题时，先要知道是系统的状态错了，还是模型没按说明调用工具。这两件事用两组检查回答，各有各的入口和开销。

| 组 | 回答什么 | 入口 | 开销 |
| :-- | :-- | :-- | :-- |
| 不调模型 | 只要调用对了，每一步的状态和交付对不对 | `./gradlew :dev:checks:integration:desktop-windows:test --tests '*SuperAgentDesktopEntryTest*'` | 约 2 分钟，不联网，结果每次相同 |
| 调模型 | 模型读了工具说明，会不会自己做出对的调用 | `./gradlew :dev:checks:integration:delivery-benchmarks:runDeliveryBenchmark -Pcases=<用例>` | 每个用例几分钟，真实 DeepSeek 调用，结果有随机性 |

- **不调模型的那组**用写死的脚本代替三个角色，按固定顺序调用真实工具，读回真实的工单、卡库和对话。状态图上的每条边在这里有证据，例如[写卡交给 personal](../../../../docs/plugin/harness/superagent-delivery.md#交出材料不等于卡片写成)的 TH01–TH03。它在发版门禁里。
- **调模型的那组**不在门禁里。先让不调模型的那组通过，再跑它；它失败时，偏离的就是模型的调用，而不是状态。结束时打印一行：跑了几个用例、交付几个、总耗时。

### 模拟用户

用例的题目是固定的，所以回答也固定：每个用例在 `answers` 里写好这位用户会说的话。产品向用户提问时，测试按顺序用下一句回答，走的是真人用的入口：某件事停下来问，就在待答里回答；助手没有开工而是反问，就作为一句新的话发出去。

`verdict.md` 记录向用户提问了几次、问了什么。不提问就完成是更好的结果；准备好的回答用完之后还在问，这次运行按没有交付结束。

用例文字见 [cases/cases.json](cases/cases.json)，原样发送，不要修正措辞。`02` 的文档是私人文件，不入库，放在 `dev/local/delivery-benchmarks/inputs/`；运行前按 sha256 核对。

`04` 从一个工作区快照起步：私人资料放在 `dev/local/delivery-benchmarks/workspaces/official-files/`，不入库；运行前按整棵目录的 sha256 核对，再把快照复制进本次用例的工作区，原快照只读。这个用例请求写卡片，只有 personal 卡片库出现卡片才算交付，单独的 workspace 报告算「未交付：没有卡片」；`verdict.md` 记录请求首先进入哪个工作区。

## 运行记录

每次运行的产物写到被忽略的 `dev/local/delivery-benchmarks/runs/<时间>-<提交>/<用例>/`，包含：

- `request.json`：实际发送的内容与入口
- `trace.jsonl`：工单状态、派工、重试、出站回执
- `delivery/`：最终交付的报告或卡片
- `verdict.md`：是否交付、耗时、失败停在哪条边、交付质量的简评

一次运行结论写一行到 `dev/local/delivery-benchmarks/runs/summary.md`，便于跨迭代对比。

## 判定

先看能否交付，再看质量：

1. **交付**：工单走到完成并且结果回到对话或卡片。中途卡住、静默失败、只有进展没有结果，都算未交付。
2. **稳定**：同一用例重跑结论一致；失败时能指出第一条偏离的状态边。
3. **质量**：报告是否回答了请求本身（`02` 以文档中的三个决策问题为准）。
