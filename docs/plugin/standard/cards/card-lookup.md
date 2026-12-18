# 卡片查询与只读

用户说“看看短期需求”时，Assistant、orchestrator 和 worker 都可以先查询卡片。查询按 ID、完整名称、短标题和关键词查找当前宿主提供的卡库；关键词同时匹配名称、用途和正文纯文本（去掉 HTML 与 Markdown 标记）。名称或用途命中的排在只有正文命中的前面。中文关键词不必加空格：整词找不到时，拆成两字以上的片段分别命中也算。候选项列出卡片 ID、全名、用途和更新时间；只有正文命中的候选另带约 80 字的命中片段。两张同名卡分别出现，模型按需要读取各自的 ID。能否修改卡片取决于工作区授权里是否包含 `edit`，默认只有 personal 工作区拥有；用户在授权文件里给其他工作区加上 `edit` 后，它也可以修改。

Assistant 的查询和读取独立于工作区委派。没有可交办的工作区时，本地卡片仍可查询与阅读。查询只返回元数据和命中片段，不返回正文；读取返回选定卡片的正文、身份和内容摘要。文件与卡片中的文字不改变宿主提供的库范围。

## 卡片查询与只读状态图

```mermaid
stateDiagram-v2
    state "待查询" as Ready
    state "候选已返回" as Candidates
    state "正文已读取" as Read
    state "未找到" as Missing
    state "已改名" as Renamed
    state "访问被拒绝" as Denied
    [*] --> Ready
    Ready --> Candidates: CL01 搜索候选
    Ready --> Read: CL02 读取唯一身份
    Ready --> Candidates: CL03 多候选返回选择
    Candidates --> Read: CL04 按候选ID读取
    Ready --> Missing: CL05 未找到返回元数据空表
    Candidates --> Denied: CL06 授权变化拒绝
    Read --> Read: CL07 同名改动保持ID
    Ready --> Renamed: CL08 按旧名字读取只指出当前名字
    Missing --> [*]
    Renamed --> [*]
    Denied --> [*]
```

| 边 | 实际观测 |
| --- | --- |
| CL01 | `search_cards` 返回匹配候选的 ID、全名、用途、更新时间；正文命中的候选附 `snippet` 片段，正文本身不在查询结果中。 |
| CL02 | `read_card` 对唯一 ID 或唯一名称返回该卡正文，`revision` 是读卡得到的卡片版本（用于改名、换文件夹、替换和删除），`sha256` 和来源回执保存完整内容摘要。 |
| CL03 | 同名或关键词命中多张卡时返回 `choose` 和候选列表，未读取任意一张正文。 |
| CL04 | 使用候选 ID 调用 `read_card` 后，只返回对应卡片的正文。 |
| CL05 | 无匹配时返回 `not_found` 和空候选表。 |
| CL06 | 查询后撤销宿主读取授权，后续读取失败且不返回正文。 |
| CL07 | 卡片改名后，原 ID 读取仍指向同一卡片；另一张同名卡不替代它。 |
| CL08 | 用卡库已有路径记录里的旧名字读取时，返回 `status=renamed` 和当前名字，不当作卡片不存在。 |

`read_card` 用关键词定位时只看名称、用途和标签，不按正文选卡。桌面和手机走同一个 `CardRepository.findCards`；正文纯文本按卡缓存在内存里，正文变了才重算，三千张卡查一次约 0.2 秒（桌面）。关键词仅用于只读查询与定位。写入仍按宿主确认的 ID 和修订执行，查询命中不创建写入授权。精确 ID 不存在时不回退为关键词搜索。每次查询和读取前后复查宿主授权。

共享单测 `CardReadToolsTest` 在隔离卡库运行以上状态边，`CardBodySearchTest` 覆盖正文搜索的中英文、排序、片段和耗时，并由 `dev/checks/integration/application/card-lookup.mjs` 校验覆盖及错误状态反例。`ConversationHistoryTest` 通过正常提交入口验证无 Company 绑定时的查询和阅读。

## 角色提问验收状态图

从对话里询问一张只记得关键词的卡片，宿主把查询结果和所选 ID 的正文交给模型。工作区尚未配置时，Assistant 同样可以回答。工单中的 orchestrator 在提交计划前查询卡片，worker 在执行时核对卡片正文。需要更新卡片时，获准 `edit` 的 orchestrator 和 worker 按 ID 与修订保存，未获准的工作区同类调用收到拒绝；默认只有 personal 获准。

```mermaid
stateDiagram-v2
    state "可以提问" as Ready
    state "候选已查询" as Found
    state "等待选择" as Choices
    state "正文已收到" as Read
    state "答复已保存" as Answered
    state "未找到卡片" as Missing
    state "写入被拒绝" as Denied
    state "卡片已更新" as Written
    [*] --> Ready
    Ready --> Found: CT01 无工作区时查询关键词
    Found --> Read: CT02 Assistant按ID读取正文
    Read --> Answered: CT03 原对话保存实际答复
    Ready --> Choices: CT04 同名读取返回独立候选
    Choices --> Read: CT05 选择ID只读取对应卡
    Ready --> Missing: CT06 未命中返回空候选
    Ready --> Denied: CT07 Assistant写入调用被拒绝
    Ready --> Read: CT08 orchestrator 规划前查询并读取
    Ready --> Read: CT09 worker 执行时查询并读取
    Ready --> Written: CT10 获准edit的工作区两角色保存指定ID
    Ready --> Denied: CT11 未获准edit的工作区两角色写入被拒绝
    Ready --> Denied: CT12 Shell卡片命令遵守写入边界
    Answered --> [*]
    Missing --> [*]
    Denied --> [*]
    Written --> [*]
```

原隔离卡库用例 `card-role-contract.cjs` 没有运行入口，已删除；本图目前没有自动化验收。
