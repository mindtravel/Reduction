# SuperAgent Beta：单 SuperAgent 与工作区子代理

状态：设计稿，待实现。  
关联：`docs/plugin/harness/superagent.md`、`docs/plugin/harness/assistant-live-conversation.md`、`docs/plugin/harness/superagent-delivery.md`。

## 1. 为什么改

现在的 SuperAgent 是“每个工作区一套”：

- 每个工作区有独立的 `orchestrator.sqlite`、master 会话和 ticket 记录。
- 工作区之间、工作区之间的卡片和文件关联，master 看不见。
- Assistant 是另一套 `ChatController/Conversation`，上下文与 SuperAgent 有差距，转接意图需要人补充。
- 卡片默认由 personal 持有写权限，跨区编辑需要 `send_request` 转交，轮次长。

根因不是单个工具，而是三个边界被绑在一起：

1. **记忆边界**被绑定到工作区；
2. **编排边界**被绑定到工作区；
3. **执行边界**也被绑定到工作区。

目标是把它们拆开：记忆和编排全局，执行仍按工作区隔离。

## 2. 目标模型

```text
Reduction
  └── superagent-beta（唯一全局 harness）
        ├── 全局 master 会话与上下文
        ├── 全局 ticket store
        ├── 全局卡片记忆
        ├── 工作区索引与摘要
        ├── AssistantFork（只读快照分支）
        └── Ticket Worker / Subagent
               每个 worker 指定一个 workspaceId
               只能使用该 workspace 的执行权限
```

### 权限原则

- Global SuperAgent 的可见范围 = 用户已授权的全部工作区、文件和卡片。
- Subagent 的执行范围 = 指定 workspace 的挂载目录、shell、文件和工具。
- AssistantFork 只继承快照的读取权，不产生写副作用。
- 工作区不再是记忆边界；它是执行边界和个人组织习惯。
- 卡片记忆归全局 SuperAgent；subagent 默认只读，只有明确授权时才写指定卡片。

## 3. 已确认的选择

- **beta 从空状态开始**：不迁移旧未完成工单。
- **beta 使用一个全局 ticket store**：ticket 必须带 `workspaceId`。
- **显式切换**：`superagent` 仍是默认；`superagent-beta` 由用户显式选择。
- **回退优先**：旧 `superagent` 的 `native-runtime/superagent-workspaces/` 不被 beta 读写。
- **稳定后再替换**：beta 通过验收后才翻转默认，再删除旧入口。

## 4. superagent-beta 插件

建议新增：

```text
plugin/harness/superagent-beta
app/desktop-global-superagent-host
```

- `HarnessPlugin.id = "superagent-beta"`
- `exclusiveGroup = "harness"`
- beta 状态根：

```text
native-runtime/superagent-beta/
```

- beta 不读取、不写入旧 `superagent-workspaces/`。
- 切换回 `superagent` 时，旧工单、旧结果和旧会话仍完整可用。
- beta 的失败不会污染旧 harness。

### 切换与回退

```text
旧 superagent（默认） ──显式选择──> superagent-beta
        ^                              |
        └──────────切回────────────────┘
```

UI 和设置只增加一个 harness 选择项；没有静默双活。beta 稳定前，默认值保持 `superagent`。

## 5. 全局状态

### Ticket

```text
Ticket {
  id
  workspaceId       # 必须指定
  origin
  assignment
  state
}
```

- 一个全局 `orchestrator.sqlite`。
- 全局 master 看到全部 ticket。
- 每个 ticket/assignment 指定 workspace。
- worker 仍按 ticket 隔离执行。

### 工作区执行

- `workspaceId` 决定挂载目录、可写文件、shell 和工具授权。
- subagent 不能跨 workspace 执行。
- 全局 master 可以读取跨区摘要，但不能绕过 ticket 的 workspace 去执行。
- 保留现有 workspace 授权、进程退出和命令沙箱约束。

## 6. AssistantFork

### 分叉时机

每次 SuperAgent 准备调用工具前，生成不可变快照：

```text
ForkSnapshot {
  forkId
  toolCallId
  masterRevision
  authorizationRevision
  visibleWorkspaceIds
  conversationContext
  card/file snippets
  pendingToolIntent
}
```

Assistant 从快照回答，不重新构造完整 SuperAgent 状态。

### 分支规则

- 只读，不写卡片、不写文件、不创建 ticket、不调用 `send_request`。
- 先回答快照中的事实；快照里没有的，明确说明当前工具还在执行。
- 不把 assistant 变成第二个完整 SuperAgent。
- 多工具并行时，每个分支有自己的 `forkId` 和 `toolCallId`。

### 合并规则

```text
工具调用前 -> ForkSnapshot
工具调用结束 -> 先写真实 tool result
             -> 追加 BtwRecord(question, answer, forkId, toolCallId, snapshotRevision)
             -> 冲突时两条都保留
             -> 迟到回答标记 stale
```

- tool result 不被 assistant answer 覆盖。
- btw 记录只追加，不重写历史。
- 取消、失败、超时都有明确终态。
- 历史消息不迁移、不改写。

### 待定

AssistantFork 是否允许只读工具尚未最终决定：

- **2A 快照回答**：推荐作为 beta v0，最快、最简单。
- **2B 快照 + 只读工具**：可作为后续增量。
- **2C 完整工具**：不采用，避免第二个 SuperAgent。

## 7. 卡片记忆与权限

目标：不再要求“必须交给 personal 才能写卡”。

建议：

- Global SuperAgent 可读写用户已授权的全部卡片。
- Subagent 默认只读；ticket 可显式授予指定卡片/目录的写权限。
- 卡片始终以稳定 ID 标识，改名和重名不破坏链接。
- CARD 记忆是全局服务，不属于某一个 workspace。
- 历史卡片不迁移；beta 直接使用现有个人库。

待定：

- **3A**：全局 master 可写全部授权卡片（推荐方向）。
- **3B**：仍只由卡片所属工作区写（不解决跨区费轮次）。
- **3C**：全局 master 写 + subagent 按卡片/目录授权（推荐与 3A 组合）。

## 8. 卡片链接的唯一格式

卡片工具和模型回复必须输出规范 Markdown：

```markdown
[卡片标题](#card=稳定ID)
```

不接受：

```markdown
[#card=稳定ID]
```

前端只负责展示规范引用；不解析、不修复裸 `[#card=]`，也不做“查不到就显示卡片”的 fallback。未知卡片和旧错误输出保持普通文字，不伪造链接，不改写存储。旧错误输出通过一次性扫描修复，不在渲染层长期兜底。

## 9. 实施阶段

### Phase 0：文档和状态机

- 全局 SuperAgent 生命周期
- Ticket `workspaceId` 状态图
- ForkSnapshot / AssistantAnswer / Merge 状态图
- 全局卡片权限状态图
- beta 切换和回退状态图

### Phase 1：beta 插件骨架

- 新增 `superagent-beta` harness 插件
- 独立状态根
- harness catalog 和显式选择
- 旧 `superagent` 默认不变
- beta 从空 ticket 开始

### Phase 2：全局 master + workspace subagent

- 一个全局 master session
- 一个全局 ticket store
- ticket 带 workspaceId
- worker 按 workspace 执行
- 先保持现有工单能力

### Phase 3：全局卡片记忆

- CARD 记忆从 workspace grant 中拆出
- 全局 master 可直接编辑授权卡片
- subagent 默认只读，按 ticket 授权写卡
- 保持稳定 ID、重名和版本冲突规则

### Phase 4：AssistantFork

- 工具调用前快照
- 只读 assistant 分支
- 工具结束合并 btw
- 多工具、迟到、取消、超时测试
- 移除 assistant 的重复 workspace 路由逻辑

### Phase 5：Beta 验证和回退

- 旧 `superagent` 与 beta 并行可选
- 使用同一批任务对照
- 验证跨区任务、实时问答、跨区写卡、重启和回退
- beta 失败可切回旧 harness，旧状态不受影响

### Phase 6：稳定后替换

满足以下条件后才翻转默认：

- 跨区任务无需人工指定工作区
- assistant 不再出现明显上下文断层
- 卡片编辑无需 personal 转交
- 回退后旧工单和旧卡片仍可用
- 人工干预次数和轮次下降

最后才删除旧 `superagent` 入口。

## 10. 必须守住的不变量

- 每个 ticket 必须有唯一 `workspaceId`。
- subagent 不能跨 workspace 执行。
- global master 不能绕过 workspace 权限做执行动作。
- AssistantFork 不能产生写副作用。
- tool result 永远优先保留，btw 只能追加。
- 旧 harness 数据不能被 beta 改写。
- beta 不做静默双活，只能显式选择。
- 历史对话不迁移、不改写。
- 卡片链接必须使用稳定 ID 和规范 Markdown。

## 11. 验收

- 两个工作区关联任务：global master 能看到，subagent 不能越界。
- 工具执行中 assistant 用快照回答，工具结束后 btw 合并且不覆盖结果。
- 卡片改名、重名、删除、撤权和跨区编辑。
- beta 切回旧 harness 后旧工单和旧卡片仍可用。
- 新消息里的卡片链接没有裸 `#card=`，未知卡片不伪造链接。
- 真实任务的人工干预次数和轮次下降。
