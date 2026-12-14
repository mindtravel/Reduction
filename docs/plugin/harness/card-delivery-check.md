# 交付前核对声明过的成品

你让助手做一份中英逐页对照卡，或把演示放进卡片播放、编辑时，主会话在接单时可以写明这次要交的成品格式。声明随任务保存，执行者在任务说明里看得到。执行者报告完成时附上成品清单；宿主逐项确认东西真的在，并检查声明过的种类有没有一张符合格式的卡。没声明时不额外要求格式，软件也不会再从你的原话里猜「中英对照」「演示」这些字眼。缺项或格式不对时，执行者会看到缺什么，任务继续处理。

## 核对结果

```mermaid
stateDiagram-v2
  state "申请完成" as Ready
  state "回到执行" as Missing
  state "结果已核实" as Accepted
  [*] --> Ready
  Ready --> Missing: CEK01 声明演示却只交普通卡
  Ready --> Accepted: CEK02 未声明时普通卡通过
  Ready --> Accepted: CEK03 原话提到中英对照但未声明
  Ready --> Missing: CEK04 清单里的卡不存在
  Ready --> Accepted: CEK05 声明演示并交合格演示
  Ready --> Missing: CEK06 声明演示但缺画面或文字
  Ready --> Accepted: CEK07 声明中英对照并交合格双语页
  Ready --> Missing: CEK08 声明中英对照但版面损坏
  Ready --> Accepted: CEK09 单页演示也符合格式
  Missing --> [*]
  Accepted --> [*]
```

CEK01–02 核对的是声明：执行者在任务说明里看到 `deliverables`，报告只交普通卡时被拒并说明缺哪种格式；执行者的任务说明在 `deliverables` 旁带上 `deliverable_format`，写明已声明种类所需的具体 HTML 格式；拒绝原因和 `card` 工具的帮助也给出同样的事实和挂载方法，执行者不必自行猜格式。CEK02–03 证明没声明就不额外要求，哪怕原话里出现「中英对照」也照常通过。CEK04 是清单里写了不存在的卡。CEK05–09 核对格式是否合法；演示和中英对照版面各只有一份定义，页面与宿主使用同一份共享测试向量，单页演示按同一口径接受。

CEK01–05 用隔离桌面宿主提交任务，检查真实派单回执、执行者收到的任务说明和实际报告。CEK06–09 用真实 PDF、分页译文及演示附件验证格式。只读获准卡片绑定的原件，不执行脚本。检查结构不能判断翻译准确性，也不代表所有设备上的视觉效果已验收。

```sh
bash gradlew :app:desktop-superagent-host:test --tests '*CardDeliveryRegressionTest'
bash gradlew :plugin:standard:cards:format:test --tests '*CardDeliveryEvidenceTest'
node --test plugin/standard/cards/format/test/js/card-format.test.mjs
node dev/checks/app/desktop-superagent-host/card-delivery.mjs
```

## 待用户定稿

正式提示词文件没有改。建议在派单提示词里补一句：

> 接单时可以传 `deliverables` 声明这次要交的成品种类：`paper` 表示中英逐页对照卡，`slides` 表示卡内可播放编辑的演示；不需要特别格式就省略。

`orchestrator_route` 的 accept 参数说明已经写入这句含义。
