# 桌面 SuperAgent 交付基准

衡量核心目标：桌面端 SuperAgent 能否稳定把一个真实请求做成交付。三个用例都走真实入口与真实模型（`deepseek-flash`），不使用夹具。

| 用例 | 档位 | 输入 |
| :-- | :-- | :-- |
| `01-orca-research` | 小 | 单句提示词 |
| `02-crypto-data-platform` | 大 | 只发一份需求文档，不附提示词 |
| `03-kaoyan-english-essays` | 大 | 单句提示词，原文保留错字 |

- **小迭代**：只跑 `01`。
- **大迭代**：三个全跑。

用例文字见 [cases/cases.json](cases/cases.json)，原样发送，不要修正措辞。`02` 的文档是私人文件，不入库，放在 `dev/local/delivery-benchmarks/inputs/`；运行前按 sha256 核对。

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
