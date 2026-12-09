# SuperAgent 工作区任务页

电脑端从卡片目录第一层文件夹行的「管理」进入这个文件夹的任务页；卡片目录本身就是目录，桌面上没有单独的「任务」标签页，任务页也不画旧的目录列表。手机端仍从「任务」进入。进入后，页面读取 Core 工单和 Session 的实际状态。打开目录、刷新和查看结果只发读取请求。停止或重试携带当前目录返回的 project、scope 和工单 ID；点击本身不会把任务显示成已停止或已重启，页面等待宿主读回。

关闭电脑端的任务页回到原来的卡片目录，焦点回到那一行的「管理」按钮。任务页里的「设置」打开这个文件夹的 harness 设置，关掉设置回到任务。标题和面包屑只用文件夹名字、「任务」和「设置」，不出现「工作区」。

完成工单与执行器退出是两件事：已有 ended、但 worker.running 仍为 true 时显示「工单已结束，执行器正在退出」。执行器退出后按 Core state 显示完成或停止。已完成工单保留的旧执行器错误不改变完成事实；尚未结束的 working 工单遇到失败回执时显示执行错误。主会话、待评估需求与等待设备确认的消息分别显示，不转换成旧 orchestrator 的待验收数。

## 桌面旧任务面板的审计

旧面板由 `plugin/standard/tasks/ui/workspace/workspace-chief.js` 画在 `#runProgress` 里，桌面顶栏的 `#openTasks` 标签打开它。每一行都从代码核实过，并给出改动后的归宿。

| 旧面板的界面或控件 | 旧位置（file:line） | 改动后 |
| --- | --- | --- |
| 工作区目录（`spaceRow` 列表、历史归档） | `workspace-chief.js:835-844`（`view==='directory'` 分支） | 桌面移除。卡片目录的第一层文件夹就是目录，任务页不再画这层列表。手机保留。 |
| 每个文件夹的任务列表 | `workspace-chief.js:845-856`、`superagent-workspace.js:55-76` | 文件夹行的“管理”打开这个文件夹的任务页。 |
| 任务详情与尝试历史 | `workspace-chief.js:507-572`、`724-784`、`superagent-workspace.js:46-52` | 同一个任务页里点任务行或“查看结果”；legacy 工作区的 `attemptDetail` 照旧展开尝试历史。 |
| 筛选（视图、类别、状态） | `workspace-chief.js:325-372` | 同一个任务页的“筛选”，只对 legacy 工作区出现；SuperAgent 工作区原本就是原生工单列表，没有这些筛选。 |
| 待答问题收件箱 | 不在面板里：`workspace-questions.js:83-90` 把 `#userQuestionButton` 插到 `.topbar-right` | 顶栏右侧的“待答”，独立于任务页和任务标签。任务详情里的单题入口保留。 |
| `@` 提到文件夹 | 不在面板里：`workspace-mentions.js:3-9` 把 `.chief-mention` 插在 `#textInput` 前；任务页另有 `workspace-chief.js:319-321` 的 `@名字` | 对话输入框上方的 `@`，以及任务页的 `@名字`，两处都保留。 |
| 刷新 | `workspace-chief.js:313-322` | 任务页的“刷新”。 |
| 新增工作区 | `workspace-chief.js:227-231` 的 `新增工作区` / `registerFolderAdder` | 卡片目录下方的“绑定磁盘文件夹”，走同一个 `new-workspace` 流程；旧面板的按钮只在手机保留。 |
| 面板里的“管理”（harness 设置） | `workspace-chief.js:319-322` 打开 `go('management')`，再挂载 `superagent-panel/host.js` | 任务页的“设置”，对话框标题是“文件夹名 · 设置”，不再是“· SuperAgent”。 |
| “用原件发起任务” | `workspace-chief.js:361-370` | legacy 已绑定文件夹的任务页里保留。 |
| 账本卡片里的 staff directory / 子任务 | `plugin/standard/cards/ui/cards.js:87-89`、`860-863` 用 `#openTasks` 判断是否挂载；`activity.js:31`、`186` 在桌面直接返回 | 桌面不再有 `#openTasks`，账本卡片按普通卡片打开；子任务面板在桌面本来就是空的。手机保留原行为。 |
| 桌面顶栏“任务”标签 `#openTasks` | `workspace-chief.js:32-37` | 桌面移除；手机保留，措辞和行为不变。 |

两条早先报告有分歧的结论，以代码为准：**待答**有自己的顶层入口，是顶栏的 `#userQuestionButton`（`workspace-questions.js:88-90`，在 `.topbar-right` 里插入，和任务标签无关）；**`@` 提到**也有自己的顶层入口，是对话输入框前的 `.chief-mention`（`workspace-mentions.js:3-9`），不是只存在于任务页。任务页里的 `@名字` 是同一能力的按文件夹快捷入口。改动后桌面唯一拿掉的是顶栏“任务”标签，待答和 `@` 都不需要它。

## 读取与导航

```mermaid
stateDiagram-v2
    direction LR
    state "工作区目录" as Directory
    state "工单列表" as List
    state "结果分页" as Result
    state "读取失败" as Error
    [*] --> Directory
    Directory --> List: NW01 打开工作区
    List --> List: NW02 刷新列表
    List --> Result: NW03 查看结果
    Result --> Result: NW04 读取下一段
    Result --> List: NW05 返回任务
    List --> Directory: NW06 返回目录
    Result --> Error: NW07 版本变化拒绝
    Error --> List: NW08 返回重读
    Directory --> Directory: NW09 丢弃迟到回复
```

结果中的 next_query 是宿主返回的不透明游标，包含 UTF16 偏移和原文修订。页面原样传回，不自行拼接下一页。原文变化时显示读取错误，回到任务重新读；不把不同修订接成一篇报告。字面正文、HTML、外部链接和脚本保持文本；只有既有卡片链接解析器认可的本地 #card 链接成为锚点。

电脑端没有旧的目录画布：NW01 由卡片目录文件夹行的「管理」触发，NW06 是关闭任务页回到卡片目录。手机端仍由「任务」打开目录画布，再用 NW01 进入工作区、NW06 返回目录。桌面的空闲状态写「等待模型配置」、空列表写「点名这个文件夹」，手机保留原来的「工作区」措辞。

## 工单事实

```mermaid
stateDiagram-v2
    state "等待配置" as Waiting
    state "已派工" as Working
    state "完成" as Completed
    state "执行器退出中" as Exiting
    state "已停止" as Stopped
    state "执行错误" as Failed
    [*] --> Waiting
    Waiting --> Working: NF01 读到执行记录
    Working --> Completed: NF02 读到完成记录
    Completed --> Completed: NF03 重开后仍完成
    Waiting --> Exiting: NF04 读到退出中记录
    Exiting --> Stopped: NF05 读到退出回执
    Working --> Failed: NF06 注入执行失败
    Failed --> Failed: NF07 刷新保持失败
    Stopped --> [*]
```

NF06、NF07 是明确标注的边界故障注入；其余状态取自 Desktop owner 的实际 SQLite / Session 测试快照。每条路径分别从等待画面开始，保留输入快照的工单与绑定身份；这些浏览器重放不把不同工单拼成一条真实执行历史。

## 实际验证

浏览器入口为 [superagent-workspace-contract.mjs](../../../../dev/checks/plugin/standard/ui/superagent-workspace-contract.mjs)，使用整个应用的 index.html、实际导航、实际 workspace-client、桌面 fetch 和手机 Android.taskRead / Native.onTaskRead。夹具只提供宿主响应，不能替换 DOM 或调用页面私有渲染函数。通用 [状态校验器](../../../../dev/checks/support/model/documented-machine.mjs)读取上面两张图，逐边核对实际 DOM，并检查篡改状态与缺失边都会失败。

```shell
node dev/checks/plugin/standard/ui/superagent-workspace-contract.mjs --source --traces D:/Reduction-review/superagent-desktop-entry-20261201/check-5/traces --evidence D:/Reduction-review/superagent-workspace-ui-20261201/source
node dev/checks/plugin/standard/ui/superagent-workspace-contract.mjs --traces D:/Reduction-review/superagent-desktop-entry-20261201/check-5/traces --evidence D:/Reduction-review/superagent-workspace-ui-20261201/packaged
```

测试在 390 和 1440 像素宽度重放等待、派工、完成、重开、停止和退出快照，逐字核对两页结果；记录只读请求和带 scope 的控制请求、DOM 状态、控件焦点、页面几何、源文件与快照摘要。额外合成场景覆盖长标题、字面恶意内容、失败、目录不可用、版本冲突和迟到响应。桌面的对话与卡片分区保留，任务区可以滚动；状态截图先真实滚动至状态文字并检查可见性。证据目录中的 report.json 区分实际 owner 快照、边界合成与故障注入，保存截图和进程 PID、关闭结果。

浏览器验证证明 Web 资源的呈现和请求合同；它不冒充真实手机安装、在线模型执行、设备 ACK 或当前用户库的交付。宿主实际测试和安装验证仍由对应所有者负责。
