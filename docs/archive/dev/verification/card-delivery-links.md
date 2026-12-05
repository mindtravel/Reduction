# 三张交付卡片的漏链排查

适用于独立工单 `fb7ca48a-e3ce-4dfc-92ac-93156e298ae3` 及其接续 `e839cb1c-e6f8-43f0-8fca-30c2e8a3cec8`。先为每张预期交付的卡建立一行记录，再查哪一步首次少了一行。隔离回归用三张虚构卡片演示整个过程。

| 每张卡要记录的值 | 取值位置 |
| --- | --- |
| 工单、交付卡 ID、标题、正文 SHA-256、交付包版本 | `/chief/receipt` 的 `cardDeliveries[]` |
| 个人库链接和个人卡 ID | 同一行的 `href` 与对 `#card=` 后内容解码所得的 ID |
| Assistant 实际收到的链接 | 本轮 `read_result` 的工具输出 `cards[]` |
| 只读查询得到的引用 | 实际读卡调用的 `card_reference` 证据，以及相应报告修订的 `cardReferences[]` |
| 用户收到的 Markdown | `/bridge/loadHistory` 中本轮、同一条 assistant 消息的 `content` |
| 页面锚点和打开结果 | 该条气泡内每个 `a` 的原始 `href`、实际打开 ID、卡片正文中的独有标记 |

### 一、在隔离环境复验

在 Reduction 源码根目录构建桌面分发，再运行回归。需要 JDK 17、Node.js、可用的 Playwright 或 playwright-core 与 Chromium。可用 `REDUCTION_TEST_JAVA`、`REDUCTION_TEST_LIBRARY` 指定已有 Java 和分发产物。证据输出目录需预先存在。

```sh
bash gradlew :desktop:installDist
REDUCTION_TEST_BROWSER=/usr/bin/google-chrome \
REDUCTION_LINK_EVIDENCE=/tmp/reduction-three-card-links.json \
node dev/checks/device/windows/card-delivery-links.cjs
```

脚本自行启动仅监听回环地址的桌面服务和模型替身，使用临时项目、配置、个人库与 Chief 工单库。本地模型替身提供可重复的规划、工具调用和回复，真实的卡片创建、冻结与发布、回执投影、消息保存和浏览器点击均由生产代码执行。测试只向这个临时服务提交工单和模拟发布。普通排查已有工单时，先读取收据，正式发布由有权人员决定。测试还会重启临时桌面进程并按消息 ID 重新读取正文，以检查链接是否真正落盘。回归脚本](../../../dev/checks/platform/desktop-common/card-delivery-links.cjs)

### 二、沿同一工单找出第一个断点

1. **核对交付回执。** 在目标实例定位明确的项目和工单 ID，用 `POST /chief/receipt`、请求头 `X-Reduction: 1` 和 JSON `{"project":"…","id":"…"}` 读取记录。按交付卡 ID 将收据和三个预期交付项逐一配对，检查 `deliveryProgress.fulfilled`、`missing`、正文摘要及 `packageRevision`。受控隔离测试还会检查尚未发布进个人库时三条收据都没有 href。
2. **核对可打开目标。** 工作区交付包经过明确发布后，再读同一工单的收据。对每个 href 执行 `decodeURIComponent(href.slice(6))`，用个人库 ID 定位。隔离测试对每一份冻结包重复同一发布请求，核对所得 href 稳定，然后对新发布时读取的 `/bridge/readCard` 正文计算 SHA-256。用户后来编辑过同一张卡时，分别记录冻结版本与当前正文。旧正文归档、工作区专有卡、未发布包、被撤销的权限都需要对应版本的实际证据，缺少 href 时保留“待发布或待核对”，卡名和工作区 ID 不足以推出个人库 ID。发布与校验](../../../plugin/harness/agent-company/jvm/src/ChiefOffice.kt) · 收据筛选](../../../plugin/harness/agent-company/jvm/src/CardDeliveries.kt)
3. **查看 Assistant 的实际工具输入。** 在隔离模型端读取对应 `read_result` 的 tool 消息，按 `tool_call_id` 与该次调用关联。比较 `cards[]` 与步骤 2 的目标集合，逐张记下缺项。普通工单引用形如 `项目/工单ID//0`；报告目录也可给出形如 `项目/工单ID/报告revision/0` 的固定引用。读取固定版本时，版本号属于汇报，不能拿卡片 SHA 或交付包版本代替。最新版应能返回其可打开的主机收据，旧版仍展示该版冻结的 Markdown。不要将较晚发布的链接移植到发布前的版本。模型自行写在报告里的链接也不足以授权 `read_card`。读取报告分页会记录阅读状态，正式工单的回执以获准的读取方式核查。[Assistant 工具投影](../../../../plugin/harness/superagent/runtime/src/host/assistant/AssistantTools.kt) · 报告分页](../../../plugin/harness/agent-company/jvm/src/ChiefTickets.kt)
4. **核对保存的最终消息。** 找到该次发言对应的 assistant 消息，将其 `content` 与步骤 3 的三个实际链接逐项比较。测试刻意让模型只在正文保留索引卡的链接，普通聊天在显示和保存前补齐本轮受信收据中的另两条，每个已交付目标在气泡中出现一次。推送通知另走 `ChiefNotifications → Conversation.acceptChiefNotification`，该入口要单独检查原始通知摘要和总结后的消息。仅在代码块内打印 href 或仅出现卡名，都不能算可点击的锚点。[普通聊天落点](../../../../plugin/standard/chat/src/conversation/ChatController.kt) · [通知落点](../../../../plugin/standard/chat/src/conversation/Conversation.kt)
5. **核对同一消息的 DOM。** 在浏览器定位该消息的 `.msg-row.assistant .bubble`，只统计其中 `a[href^="#card="]`。读取 `getAttribute('href')`，对三个目标分别核对恰好一次。若 Markdown 有而 DOM 没有，检查转义、反引号、渲染与净化。若 DOM 已正确但点击失败，记录事件实际命中的元素、是否已被其他监听器取消，以及当前编辑器是否阻止离开。[Markdown 渲染](../../../../plugin/standard/cards/ui/render/components/markdown-renderer.js) · [点击分派](../../../../plugin/standard/ui/resources/js/app.js)
6. **逐张点击，核对身份与正文。** 每次回到同一气泡，点击一条真实链接，等读取页面完成。比较 `localStorage.getItem('reduction.openCard')` 与预期个人 ID，再核对可见的 `iframe.card-html-frame` 正文只包含该卡的独有标记。遇到同名卡时，以 ID、冻结摘要和获得授权的正文标记判定。[打开与恢复](../../../../plugin/standard/cards/ui/cards.js)

### 三、隔离结果与原工单边界

| 合成卡 | 用于核对打开结果的标记 |
| --- | --- |
| Link fixture/Index | `SYNTHETIC-INDEX-03` |
| Link fixture/Detail A | `SYNTHETIC-A-17` |
| Link fixture/Detail [B] | `SYNTHETIC-B-29` |

本次复现时，三条有效收据都已到达 Assistant，模型只输出第一条链接，旧普通聊天路径将另外两条漏在持久消息之外。修复后的隔离记录给出当次生成的三个交付 ID、三个个人 ID、正文摘要、实际 Markdown 与点击结果。逐卡证据](../../../dev/verification/three-card-delivery-links/result.json)

对原生工单 `3b3bb6b9` 的单独复核得到七次成功读卡、零份结构化卡片交付。同一节点文本与冻结报告各含三个卡片链接，发布摘要含零个。上述计数将排查范围缩小到只读报告向摘要或 Assistant 传递链接的环节。原设备持久消息与 DOM 的具体结果仍须用当时对应的修订核实。

### 四、区分查到原卡和交付新卡

运行 `node dev/checks/device/windows/card-delivery-links.cjs --read-references`。隔离用例让 Staff 七次读取合成个人卡，报告引用其中三张。验收时逐项检查以下记录。

1. 检查每次宿主读卡调用是否以 `ok` 返回，核对卡 ID、当时标题和正文 SHA-256。只读回执的种类为 `card_reference`。目录枚举、未获准返回的调用以及工作区专属卡不产生个人卡查询引用。
2. 读取固定修订的 `cardReferences[]`。其中每个目标同时有宿主读卡证据和主管报告或已完成节点中对同一稳定 ID 的 Markdown 引用。仅出现在代码示例中的链接、模型填写的其他卡地址、未引用的旁证都不进入这一集合。`cardDeliveries[]` 继续单独记录交付。
   同一 ID 有多个成功读取版本时，该行的标题和 SHA-256 取报告生成前最后一次成功读取的版本。逐次版本可回到各次工具调用核对。
3. 对照普通聊天的 `read_result.cardReferences[]`、持久消息、气泡实际 href 与打开后的 ID。点击权由用户行使。Assistant 调用 `read_card` 仍须用户点名或本轮取得正式交付凭据。历史票据如果只剩调用次数、指纹或模型报告，继续记录“历史身份待核对”；须保留其原有修订。只读查询回归](../../../dev/checks/platform/desktop-common/card-read-references.cjs)
4. 通知摘要另查当次通知的 `cardLinks[]`。核对摘要生成前后、提早订阅和工单完成后补订的结果。新通知遇到未经证实的卡片地址时保留标签文字，仅为有凭证的卡生成可点击目标。旧报告的原始 Markdown 始终可以按修订回读。历史报告和通知契约](../../../platform/windows/test/CardReadReferenceContract.kt)

只读查询的独立 Edge 实测逐张记录了 DOM 链接、打开后的卡片 ID 和可见正文标记。重启后，同一条消息的摘要与三个目标也逐项相同。只读查询逐卡证据](../../../dev/verification/three-card-delivery-links/read-only-query.json)
