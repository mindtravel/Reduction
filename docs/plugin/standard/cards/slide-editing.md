# 在演示卡片里改一个词

打开第 18 页，选中图上的「主助手」。可以自己输入「总协调」，也可以输入「换成总协调」让 AI 改。两种改法都只改变选中的文字，点撤销可以回到原样。讲稿里有相同的字也不跟着变。原附件一直保留。

卡片导出菜单里的「HTML · 演示网页」或对话里的 `card export` 会交回这份演示附件的原网页：翻页播放程序仍在，页面上已保存的改字写进网页数据。导出先经过统一公开快照和隐私规则；没有演示附件的卡片不能导出 HTML。

卡片保存原件引用和修改过的文字。选区由页码、该页文字的位置和原值共同确定。AI 只收到选中文字和指令，只能交回文字。等待时如果切页、换选区、改字、撤销或关闭，迟到的答案失效。卡片本身仍由已有编辑器保存、解决版本冲突。

## 局部改字

```mermaid
stateDiagram-v2
  state "未打开" as Closed
  state "查看" as Viewing
  state "等待" as Waiting
  [*] --> Closed
  Closed --> Viewing: DE01 读取分页数据
  Closed --> Closed: DE02 拒绝不支持的格式
  Viewing --> Viewing: DE03 手改所选文字
  Viewing --> Waiting: DE04 请求改字
  Waiting --> Viewing: DE05 接受文字结果
  Waiting --> Viewing: DE06 放弃过期或无效结果
  Viewing --> Viewing: DE07 撤销
  Viewing --> Viewing: DE08 重做
```

DE01–02 读取实际页数，不运行附件里的绘图代码。DE03–06 比较修改前后的页码、原值、版本和请求正文。DE07–08 比较保存的局部记录。演示保存局部改字；导出 HTML 走 `export-routes.json` 登记的格式、公开快照和隐私投影，不在页面里另走下载脚本。

## 导出演示 HTML

```mermaid
stateDiagram-v2
  state "卡片有演示附件" as Ready
  state "等待公开快照" as Snapshot
  state "演示网页已生成" as Staged
  state "文件已导出" as Exported
  state "未导出" as Refused
  [*] --> Ready
  Ready --> Snapshot: EH01 选择导出 HTML 或调用 card export
  Snapshot --> Refused: EH02 卡片没有演示附件
  Snapshot --> Refused: EH03 有私密标记且设置为停止导出
  Snapshot --> Staged: EH04 移除私密内容或没有私密标记
  Staged --> Exported: EH05 写入已保存改字并发布文件
  Staged --> Refused: EH06 复核时卡片或原件已变化
  Exported --> [*]
  Refused --> [*]
```

EH01–06 核对导出菜单和 `card export` 走同一入口，文件是演示附件的原网页且保留播放程序。用隔离浏览器打开导出文件翻页，看到保存后的改字；无演示附件的卡、含 `<card-private>` 的卡在「停止导出」规则下不产生文件，在「移除私密内容」规则下只交付公开部分。

## 打开和翻页

把带画面的演示 HTML 拖进卡片，点图上的文字即可修改。普通脚本演示如果只有分页数据，显示可改的文字和讲稿，明确提示缺少画面。普通网页仍作为附件。画面来自文件末尾 `script[type="application/json"]#card-pages` 中的 drawings 数组，每项为一页静态 SVG，data-slot 对应此页可改文字的序号，data-image 引用内嵌位图。只复制允许的图形、几何属性、纯色和文字，不载入页面脚本、事件、外部资源和样式表。

```mermaid
stateDiagram-v2
  state "等待附件" as Idle
  state "当前页" as Page
  state "输入修改" as Draft
  state "可重试" as Retry
  [*] --> Idle
  Idle --> Page: DV01 打开指定页
  Idle --> Retry: DV02 原件不可用
  Retry --> Page: DV03 重试成功
  Page --> Page: DV04 翻页
  Page --> Draft: DV05 选择文字
  Draft --> Page: DV06 修改写进卡片草稿
  Draft --> Page: DV07 切页取消等待
  Draft --> Draft: DV08 版本变化保留输入
```

演示格式只在 `slide-format.js` 定义一份；单页演示也按同一格式打开和交付。DV01–04 看页码、讲稿和画面。DV05–08 读取编辑框、卡片实际保存的局部记录和重新打开后的画面。页码只作本机阅读进度，不因翻页重写卡片。每次改字都先检查当前卡和原附件，已有变动时保留输入。私密内容不允许直接发送模型。
