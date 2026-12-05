# 桌面 SuperAgent 交付基准

衡量核心目标：桌面端 SuperAgent 能否稳定把一个真实请求做成交付。这些用例都走真实入口与真实模型（`deepseek-flash`），不使用夹具。

| 用例 | 档位 | 输入 |
| :-- | :-- | :-- |
| `01-orca-research` | 小 | 单句提示词 |
| `02-crypto-data-platform` | 大 | 只发一份需求文档，不附提示词 |
| `03-kaoyan-english-essays` | 大 | 单句提示词，原文保留错字 |
| `04-official-files-card` | 大 | 工作区快照（482 个文件），单句提示词 |
| `05-talk-then-card` | 小 | 七轮对话、一张种子卡片 |

- **小迭代**：只跑 `01`。
- **大迭代**：`01`–`04` 全跑。
- **对话用例**：单独跑 `05`，见下节。

## 对话用例（`05-talk-then-card`）

这个用例走的是[助手的实时对话](../../../../docs/plugin/harness/assistant-live-conversation.md)那条路：读卡、连着聊、问进度、确认后只交一次，最后卡片写成。它不在发版门禁里。

```sh
. dev/build/env.sh && ./gradlew :dev:checks:integration:delivery-benchmarks:runDeliveryBenchmark -Pcases=05 --console=plain
```

用例文件里，`turns` 按顺序写下用户要说的话。上一轮助手的回复保存进对话后，下一轮才发出，不靠 sleep 猜。`{"say":"…","after":"delivered"}` 表示先等前面交出去的活结束再发这句。`cards` 在开跑前把卡片放进 personal 卡库，给第 1 步读。想试一版还没定稿的助手对话提示词时，给用例加 `promptDraft` 指向那份文本：它只写进本次运行自己的 `<config>/workflow/prompts/assistant-dialogue.txt`，不改仓库里的正式提示词。第 05 个用例现在用的是正式提示词。`confirmationTurn` 是用户说「记成卡片」的那一轮。

两类结论分开：

| 谁决定 | 看什么 |
| :-- | :-- |
| 钟表 | 每轮从发出到助手回复保存的毫秒数、这一轮新建的请求数。确认轮之前出现请求、全程不是恰好一张请求、最后没有卡片，都直接判失败。确认前有轮次超过 `liveTurnBudgetSeconds`（默认 20 秒）记为慢，只报告，不影响通过。 |
| 模型判定 | 跑完后额外一次模型调用（与模拟用户同一地址和模型，temperature 0），看完整对话、每轮测量和最终卡片正文，逐轮判断回复有没有真回答问题，卡片有没有写下谈定的内容（包括改过的那条规则、不写用户否定的内容）。输出严格 JSON；解析不了按判定失败处理，绝不算通过。 |

`verdict.md` 和 `summary.md` 的那一行会带上每轮毫秒、每轮新建工单数、判定 JSON 和第一个失败的硬检查或判定项。

## 两组检查，分开调用

一条链出问题时，先要知道是系统的状态错了，还是模型没按说明调用工具。这两件事用两组检查回答，各有各的入口和开销。

| 组 | 回答什么 | 入口 | 开销 |
| :-- | :-- | :-- | :-- |
| 不调模型 | 只要调用对了，每一步的状态和交付对不对 | `./gradlew :dev:checks:integration:desktop-windows:test --tests '*SuperAgentDesktopEntryTest*'` | 约 2 分钟，不联网，结果每次相同 |
| 调模型 | 模型读了工具说明，会不会自己做出对的调用 | `./gradlew :dev:checks:integration:delivery-benchmarks:runDeliveryBenchmark -Pcases=<用例>` | 每个用例几分钟，真实 DeepSeek 调用，结果有随机性 |

- **不调模型的那组**用写死的脚本代替三个角色，按固定顺序调用真实工具，读回真实的工单、卡库和对话。状态图上的每条边在这里有证据，例如[写卡交给 personal](../../../../docs/plugin/harness/superagent-delivery.md#交出材料不等于卡片写成)的 TH01–TH03。它在发版门禁里。
- **调模型的那组**不在门禁里。先让不调模型的那组通过，再跑它；它失败时，偏离的就是模型的调用，而不是状态。结束时打印一行：跑了几个用例、交付几个、总耗时。

### 模拟用户

用例的题目是固定的，所以提出它的用户也是固定的：每个用例在 `persona` 里写明这位用户是谁、想要什么。产品向用户提问时，测试让同一个模型按这段设定回答，走的是真人用的入口：某件事停下来问，就在待答里回答；助手没有开工而是反问，就作为一句新的话发出去。

模拟用户的每次回答是一次真实模型调用，算在调模型这组的开销里。`verdict.md` 记录向用户提问了几次、问了什么、答了什么。不提问就完成是更好的结果；同一次运行里提问超过 3 次，按没有交付结束。
