# 交付前打开卡片检查

你要求「把论文做成中英逐页对照卡片」，收到的卡应该能打开英文原件、按页查看中文。你要求「演示在卡片里播放、编辑」，卡里需要真正的画面和可选中文字。只有一篇介绍、外链或文件名时，助手会看到缺什么，工单继续处理。只要求整理笔记、讨论做法或提供普通卡片时，仍按原来的交付方式验收。

## 核对结果

```mermaid
stateDiagram-v2
  state "申请完成" as Ready
  state "回到执行" as Missing
  state "结果已核实" as Accepted
  [*] --> Ready
  Ready --> Missing: CEK01 论文只有文字卡
  Ready --> Missing: CEK02 演示只有文字卡
  Ready --> Missing: CEK03 未声明要求的卡片
  Ready --> Accepted: CEK04 普通卡片
  Ready --> Accepted: CEK05 双语页与原件对应
  Ready --> Accepted: CEK06 演示画面含可编辑文字
  Ready --> Missing: CEK07 原件或译文损坏
  Ready --> Missing: CEK08 缺少可用画面或可编辑文字
  Ready --> Missing: CEK09 指定 PaperHelper 中英标注
  Ready --> Missing: CEK10 随演示原件要求卡内直接编辑
  Missing --> [*]
  Accepted --> [*]
```

HF05 首次偏离在 CEK01–02。旧版只核对卡名和访问权，文字卡也进入完成状态。要求取自工单绑定的用户输入，报告中的说明、交付物类型和空数组都不能取消。每项指定格式至少需要一张通过检查的卡。普通权限、未完成报告和纯文字答复语义保留。

CEK01–04、09–10 用隔离桌面宿主提交工单，检查拒绝回执和实际报告。用户说「下载论文，用 PaperHelper 做成中英标注」也属于双语阅读请求。随演示附件说「放在卡片内能直接编辑」，从用户原始附件识别演示。CEK05–08 用真实 PDF、分页译文及演示附件验证格式。只读获准卡片绑定的原件，不执行脚本。检查结构不能判断翻译准确性，也不代表所有设备上的视觉效果已验收。

```sh
bash gradlew :app:desktop-superagent-host:test --tests '*CardDeliveryRegressionTest'
bash gradlew :plugin:standard:cards:tools:test --tests '*CardDeliveryEvidenceTest'
node dev/checks/app/desktop-superagent-host/card-delivery.mjs
```
