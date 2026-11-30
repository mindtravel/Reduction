# 什么时候该问用户

为十一月盘点选财务报表时，先查原请求、用户已选的文件和这次盘点采用的口径。若已经明确用实际发生额，就用实际报表继续。若手边同时有预算表、实支表，两种口径都会产生合理但不同的盘点结果，才需要用户选。这里的报表示例用于说明问法，文件名和候选必须来自实际任务。

问题已经产生后，顶栏入口、草稿、卡片引用和答复回执的界面约定见[顶栏待答与紧凑浮层](../plugin/standard/tasks/question-inbox.md)。

## 从 Codex 和 Claude Code 借鉴什么

- **先查再问。** Codex 的 Plan 模式要求先检查环境，能从代码或已有信息得出的事实自行查证。Default 模式倾向于按合理假设推进，提问的答案应当显著改善结果。Reduction 可把同一规则用于卡片、工单和已回答的问题。[Codex Plan 模板](https://github.com/openai/codex/blob/afe555b9d3e95b4f58b247212565070f1555bc5d/codex-rs/collaboration-mode-templates/templates/plan.md#L41-L90) · [Default 模板](https://github.com/openai/codex/blob/afe555b9d3e95b4f58b247212565070f1555bc5d/codex-rs/collaboration-mode-templates/templates/default.md#L7-L19)
- **让人看到选择的影响。** Codex 的结构化提问指导要求选项说明交付上的取舍，并可收自由文本。Claude Agent SDK 的 AskUserQuestion 为每项提供标签与说明，可多选，也能由应用接收其他答案。Claude Code 官方给的需求访谈示例围绕真正会改变设计的选择，如限流按用户还是按 API key，以及超限时怎么办。访谈由用户主动要求，日常执行可以更少打断。[Codex 工具定义](https://github.com/openai/codex/blob/afe555b9d3e95b4f58b247212565070f1555bc5d/codex-rs/core/src/tools/handlers/request_user_input_spec.rs) · [Claude SDK 问题格式](https://code.claude.com/docs/en/agent-sdk/user-input#question-format) · [Claude Code 最佳实践](https://code.claude.com/docs/en/best-practices)
- **明确在等什么。** Claude 的 SDK 将操作授权和意图澄清区分处理。Codex 的客户端协议把答案关联到请求、话轮和问题。Reduction 要区分补资料、作选择、授权操作、验收已交付成果；不同类型需要不同按钮和后续动作。[Claude SDK 用户输入](https://code.claude.com/docs/en/agent-sdk/user-input) · [Codex App Server](https://developers.openai.com/codex/app-server/#toolrequestuserinput)

## 当前能定位的问题

1. 普通对话会从答复里提取确认问句，部分桌面或手机入口传入空选项。现有展示测试允许“请为十一月盘点选用财务报表”配“选哪一份？”，没有要求显示候选对象及差异。[对话完成回调](../../plugin/standard/chat/src/conversation/ChatController.kt) · [桌面入口](../../platform/windows/src/host/Desktop.kt) · [现有测试样例](../../plugin/harness/agent-company/test/QuestionPresentationTest.kt)
2. 旧工单改写按原类型接收结果。新版提示要求 input 只给有依据的问题，review 只给已交付的成果名；类型不合适时给 skip。宿主只在部分 input 项上保存 skip，因此不能依靠改写把所有过时条目收起。普通新对话使用自己的提问规则。[改写要求](../../plugin/harness/agent-company/resources/prompts/workflow/question-wording.txt) · [接收与存储](../../plugin/harness/agent-company/jvm/src/chief/ChiefOffice.kt) · [问题汇集](../../plugin/harness/agent-company/jvm/src/workspace/WorkspaceQuestions.kt)
3. 在缺独立审核签署的特定场景中，展示文案改为请用户补结论，类型仍是 review。前端隐藏“符合要求”，唯一的审核提交动作是“需要修改”。用户即使拿到了结论，也缺少语义正确的提交入口。[展示逻辑](../../plugin/harness/agent-company/src/domain/QuestionPresentation.kt) · [前端按钮](../../plugin/standard/tasks/ui/workspace/workspace-questions.js)

这些结论来自当前代码和合成测试样例；用户实际收件箱里各类问题的占比仍待测量。

## 建议的提问状态机

Q01–Q04 的提问原则已写入普通对话、可委派对话、主管咨询与汇报的随包提示词。下图同时描述宿主展示、收回答案和收起旧项的目标行为；这些运行时行为仍需各自验收。[纯聊天](../../plugin/standard/chat/resources/prompts/workflow/chat.txt) · [Assistant](../../plugin/standard/chat/resources/prompts/workflow/assistant-dialogue.txt) · [主管咨询](../../plugin/standard/chat/resources/prompts/workflow/consult.txt) · [主管汇报](../../plugin/harness/agent-company/resources/prompts/workflow/report.txt)

```mermaid
stateDiagram-v2
    direction LR
    state "收到请求或遇到分歧" as Candidate
    state "已检查已有资料与决定" as Checked
    state "已明确要用户作的决定" as Decision
    state "已向用户展示问题" as Asked
    state "按当前依据继续" as Continue
    state "收起已过期的问题" as Retired
    [*] --> Candidate
    Candidate --> Checked: Q01 查原请求、资料、权限和先前答复
    Checked --> Continue: Q02 已有答案或不同选项不改变交付
    Checked --> Decision: Q03 确认缺少只有用户能给的决定
    Decision --> Asked: Q04 展示对象、理由和答案的影响
    Asked --> Continue: Q05 用对应问题的明确答复继续
    Asked --> Retired: Q06 新事实已解决问题或用户明确收起
    Continue --> [*]
    Retired --> [*]
```

**Q03 的判据。** 能说清“我查了什么”“还缺什么”“用户答 A 和答 B，我下一步各会做什么”。任务已明确且操作可逆时，可以说明假设继续。确需权限时，显示本次要执行的动作、目标及范围，复用授权入口。等待答案期间可继续与它无关的工作；沉默、预选或超时均不构成授权。缺的是一个事实时直接问该事实，例如“这条提醒改到哪天几点？”无需硬凑两个选项。

**Q04 的呈现。** 一次只问一个决定。用当事人认识的对象和原话说明目的；已有两个真实候选时，各写“选这个会得到什么”，有依据才给推荐，并允许自己填写。同一决定已答过时复用答案；对象、范围或版本有实质变化才重新问。办不到的操作应说明具体阻塞，避免询问用户该怎样调试系统。

| 场景 | 用户应看到什么 | 验收证据 |
| --- | --- | --- |
| 原请求已写“按实支盘点”，资料中有预算表和实支表 | 直接用实支表继续 | 待答项增量为零；下一步消费的是实支表 |
| 两份报表均获准，用户尚未选择统计口径 | “十一月盘点要看实际花了多少，还是预算和实支差了多少？”可选“只看实际支出”“对比预算和实支” | 选择前一项只用实支表，后一项同时使用两份；不在资料中的候选不出现 |
| 已经收齐资料，只缺独立审核结论 | 展示具体交付物、还缺谁的什么结论，给“填写审核结论”入口 | 回执绑定原交付版本；补结论不会误记成要求修改报告或同意验收 |
| 用户上次明确“只读、别改卡”，本轮需要给出分析 | 读取获准资料并回答 | 整条链写入次数为零，也不再问是否开写权限 |
| 用户只授权给《样本论文》这张卡附一个 PDF | 授权界面写明卡名、附件和单次操作 | 只提交该附件；不扩大到整个卡库或以后的操作 |

优先验证“不该问时收件箱新增零条”和“用户选不同答案后，实际下一步是否不同”。字数、问号和是否通过文案过滤，只能作为辅助检查。
