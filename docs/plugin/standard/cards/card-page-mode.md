# 打开的卡片页处于什么状态

打开卡片页，先看到的是目录。点一张卡，目录让位给卡片正文；正文可以读，点一下或按「编辑」就进入编辑；编辑完成返回目录，目录又回来了。点目录里的原件（Markdown、PDF、论文）时，卡片页显示的是那份文件而不是卡片。新建卡片时，拿到的是一个还没有名字的草稿，第一次保存后它才变成一张普通卡片。

这些是同一块卡片页的五种样子。它们由一个不碰页面、不调用宿主的纯状态模块记着，页面每次只根据它的当前值决定画什么。

## 卡片页模式状态

```mermaid
stateDiagram-v2
    direction LR
    state "关闭：目录占据卡片页" as Closed
    state "阅读：卡片正文整页显示" as Reading
    state "编辑：正文和名称可改" as Editing
    state "新建：空白草稿正在编辑" as Fresh
    state "原件：目录里的文件在阅读" as Source
    [*] --> Closed
    Closed --> Reading: PM01 点开目录里的卡片
    Reading --> Reading: PM02 在卡片里再打开一张卡片
    Editing --> Reading: PM03 在编辑中用路径打开另一张卡片
    Source --> Reading: PM04 从原件或路径回到卡片
    Closed --> Source: PM05 点开目录里的原件
    Reading --> Source: PM06 阅读时打开任务里的原作
    Editing --> Source: PM07 编辑时打开任务里的原作
    Source --> Source: PM08 换一个原件
    Closed --> Fresh: PM09 从目录新建卡片或恢复新草稿
    Reading --> Fresh: PM10 恢复卡片后又恢复新草稿
    Reading --> Editing: PM11 点卡片正文进入编辑
    Fresh --> Editing: PM12 新卡片第一次保存
    Reading --> Closed: PM13 返回目录或删除卡片
    Editing --> Closed: PM14 编辑后返回目录或删除卡片
    Fresh --> Closed: PM15 新建后返回目录
    Source --> Closed: PM16 从原件返回目录
```

纯模块在 `plugin/standard/cards/ui/card-page-mode.js`。状态值是 `closed`、`read`、`edit`、`new`、`source`；只有 `open-card`、`open-source`、`start-new`、`start-edit`、`close` 五个具名事件能改变它。页面脚本在事件发生时再做保存键、释放原件阅读器和重画页面这些副作用。

## 每条边的判据

测试直接驱动纯模块：从 `closed` 出发，按图上的编号回放事件，核对每一步之后的状态。下表里的「页面判据」说明卡片页在真实页面里读到的结果，浏览器检查仍按这些判据核对用户看到的行为。

| 边 | 事件 | 从 → 到 | 页面判据 |
| --- | --- | --- | --- |
| PM01 | open-card | 关闭 → 阅读 | 目录隐藏，卡片正文显示，地址栏记录打开卡片 |
| PM02 | open-card | 阅读 → 阅读 | 换成另一张卡的正文，仍在阅读 |
| PM03 | open-card | 编辑 → 阅读 | 先保存当前修改，再显示选中的卡 |
| PM04 | open-card | 原件 → 阅读 | 文件阅读器收起，显示卡片正文 |
| PM05 | open-source | 关闭 → 原件 | 目录隐藏，显示文件内容而不是卡片 |
| PM06 | open-source | 阅读 → 原件 | 卡片正文换成文件内容 |
| PM07 | open-source | 编辑 → 原件 | 按离开规则处理后显示文件内容 |
| PM08 | open-source | 原件 → 原件 | 换成另一个文件，阅读器跟着换 |
| PM09 | start-new | 关闭 → 新建 | 目录隐藏，出现空白草稿和名称输入框 |
| PM10 | start-new | 阅读 → 新建 | 已恢复的卡片让位给空白草稿 |
| PM11 | start-edit | 阅读 → 编辑 | 正文变成可编辑，出现保存状态 |
| PM12 | start-edit | 新建 → 编辑 | 保存成功后草稿有了卡片身份，仍是编辑 |
| PM13 | close | 阅读 → 关闭 | 目录重新显示，有未保存修改时先拦下 |
| PM14 | close | 编辑 → 关闭 | 保存草稿后回到目录 |
| PM15 | close | 新建 → 关闭 | 离开检查通过后回到目录 |
| PM16 | close | 原件 → 关闭 | 收起阅读器，回到目录 |

## 正文刚出现时点一下

从目录重新打开刚保存的卡片（PM01），看到新正文就点一下（PM11），这一次点击应当进入编辑。只读卡仍留在阅读状态。图片、字体加载的快慢不应改变结果。

1.0.194 试装时，目录用例在重开卡片或点击正文时超时。用 `node dev/checks/plugin/standard/ui/card-first-click.mjs` 暂缓返回图片，PM01 已能读到「改过的正文」，PM11 预期进入编辑，实际仍在阅读。卡片曾等到所有图片载入后才绑定点击。现在先载入空白框架，在同一次回调中放入已清理的正文并绑定交互。用例只点一次，也覆盖只读卡。

## 约定

- 状态模块只有当前值和两个查询方法：`edge(event)` 返回当前状态会走的那条边，`transition(event)` 走一条具名事件并返回新状态。没有事件时它不会自己变化，也不读写浏览器存储。
- 页面脚本里 `show(mode)` 那种只重画、不换状态的调用改成直接重画；真正换状态的地方发出上表的事件。
- 新建卡片保存时可能已经有一张被恢复的卡在阅读，所以 `start-new` 同时存在于关闭和阅读两个起点。
- 打开原件和打开卡片共用一套入口（`openDocument`），所以阅读或编辑中也能落到原件；来源不改变目标状态。
- 从目录里的原件点路径上的文件夹再选卡，会回到阅读；这是 PM04。
