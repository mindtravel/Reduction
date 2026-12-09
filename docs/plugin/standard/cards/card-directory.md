# 卡片目录的展开与收起

打开卡片页，先看到的只有最上面一层：不在任何文件夹里的卡片，和顶层文件夹的名字及各自的卡片数。想看哪个文件夹，点它，它展开一层；里面的子文件夹仍是收着的，再点才展开。展开过的文件夹下次打开应用时还是展开的。

从一张打开的卡片点「回到目录」，或在路径上点某个文件夹，目录会把通往它的每一层都展开，并滚到那里。这样读完一张卡回来，不用重新一层层找。

卡片再多，打开目录时也只画顶层这些行；库里有两百张卡、五十个文件夹时，首屏仍是十几行。

## 目录折叠状态

```mermaid
stateDiagram-v2
    direction LR
    state "收起：只显示文件夹名和卡片数" as Collapsed
    state "展开：显示这一层的卡片和子文件夹" as Expanded
    [*] --> Collapsed
    Collapsed --> Expanded: CD01 点文件夹
    Expanded --> Collapsed: CD02 再点一次
    Collapsed --> Expanded: CD03 回到目录或点路径上的文件夹
    Expanded --> Expanded: CD04 重新载入页面
    Collapsed --> Collapsed: CD05 新出现的文件夹或重新载入页面
```

每条边的判据都从页面读：文件夹行的 `aria-expanded`，以及它下面是否画出了子行。

| 边 | 判据 |
| --- | --- |
| CD01 | 该文件夹 `aria-expanded` 变为 `true`，其直接子行出现；子文件夹自己仍为 `false` |
| CD02 | `aria-expanded` 变为 `false`，其下所有层级的行都被移除 |
| CD03 | 目标文件夹及其每一级上层都为 `true`，目标文件夹行在可见区域内 |
| CD04 | 重新载入后，之前展开的文件夹仍为 `true` |
| CD05 | 没有被展开过的文件夹在载入后为 `false`，包括之后才出现的新文件夹 |

## 绑定了磁盘目录的文件夹行

第一层文件夹如果和工作区同名，而且那个工作区绑定了磁盘目录，这一行就显示工作区的事实：名字、读写或只读、成功/进行中/等你/中断四个数、打开文件夹的图标和管理按钮。展开它只显示卡片，不显示任务。名字相同但没有绑定目录的文件夹仍是普通文件夹。

卡片目录本身不认识工作区或任何一种 harness。它只提供一个很小的扩展点：外部可以登记“再显示哪些第一层文件夹”“怎样装饰一条第一层文件夹行”，以及“把哪个磁盘文件夹绑定成第一层文件夹”。任务界面从这个接口登记装饰和新增流程；没有登记时目录和以前完全一样。内置的 `personal` 工作区不当作绑定了用户目录的文件夹，它的卡片留在原来的位置，四个数也不在这条路上显示。

卡片页默认只有卡片和这些文件夹行，旧的工作区面板不再默认出现，所以同一个绑定文件夹不会在一屏里画两遍，页面上也没有“工作区”三个字。点文件夹行的“管理”打开这个文件夹的任务：先是这个文件夹的任务列表和筛选，点一个任务是它的详情和尝试历史，刷新和 `@名字` 也在那里。桌面端没有单独的“任务”标签页，卡片目录就是目录。管理里再点“设置”打开这个文件夹的 harness 设置；关掉设置回到任务，关掉任务回到原来的卡片目录。待答问题仍在顶栏的“待答”，`@` 仍在对话输入框上方，两者都不依赖任务标签页。“绑定磁盘文件夹”仍在目录下方，走原来的新增工作区流程。

```mermaid
stateDiagram-v2
    direction LR
    state "普通文件夹" as Plain
    state "绑定的文件夹，四个数已知" as Decorated
    state "绑定的文件夹，任务数未知" as CountsUnknown
    state "绑定的文件夹，目录不可用" as DirectoryUnavailable
    state "已展开" as Expanded
    state "管理查看中" as Managing
    state "任务详情" as TaskDetail
    state "harness 设置" as Settings
    [*] --> Plain
    Plain --> Decorated: FD01 画出绑定了磁盘目录的文件夹
    Plain --> CountsUnknown: FD02 绑定但未报告四个数
    Plain --> DirectoryUnavailable: FD03 匹配到没有可用目录的工作区
    Decorated --> Expanded: FD04 展开
    Expanded --> Decorated: FD05 收起
    Decorated --> CountsUnknown: FD06 计数变为未知
    CountsUnknown --> Decorated: FD07 计数到达
    Decorated --> DirectoryUnavailable: FD08 目录变为不可用
    DirectoryUnavailable --> Decorated: FD09 目录恢复
    Decorated --> Managing: FD10 点管理打开这个文件夹的任务
    Managing --> Decorated: FD11 关闭管理回到卡片目录
    Managing --> TaskDetail: FD12 打开一个任务
    TaskDetail --> Managing: FD13 返回任务
    Managing --> Settings: FD14 点设置打开 harness 设置
    Settings --> Managing: FD15 关闭设置回到任务
```

每条边都从页面读：行的 `directory-workspace` 类、权限文字、`[data-task-count]`、文件夹图标和 `aria-expanded`。

| 边 | 判据 |
| --- | --- |
| FD01 | 行有 `directory-workspace` 类，四个 `[data-task-count]`、读写/只读、文件夹图标和管理按钮都在 |
| FD02 | 行已装饰，没有四个数，出现“任务数未知” |
| FD03 | 权限显示“目录不可用”，没有文件夹图标，管理按钮仍在 |
| FD04 | `aria-expanded` 变为 `true`，其下出现卡片行；装饰控件不会出现在子行里 |
| FD05 | `aria-expanded` 变为 `false`，其下所有行被移除 |
| FD06 | 四个数消失，出现“任务数未知” |
| FD07 | 四个数出现，“任务数未知”消失 |
| FD08 | 权限变为“目录不可用”，文件夹图标消失 |
| FD09 | 权限恢复为读写/只读，文件夹图标重新出现 |
| FD10 | 管理任务视图出现（`#runRows` 的 `data-screen="tasks"`），标题含这个文件夹的名字和“任务”；列表是这个文件夹的任务，`#runProgress` 可见，卡片目录隐藏（`#cardList` 和目录下方操作都不可见），面包屑是“卡片 › 文件夹名”，页面可见文字不含“工作区” |
| FD11 | 任务视图隐藏，`#runProgress` 加回 `hidden`，卡片目录重新出现，`#cardList` 里的这一行仍是装饰过的文件夹行，焦点回到这一行的“管理”按钮，页面可见文字不含“工作区” |
| FD12 | 任务视图换成任务详情（结果正文、摘要或尝试历史出现），面包屑是“卡片 › 文件夹名 › 任务详情”，并有“返回任务”或文件夹面包屑可回到列表 |
| FD13 | 任务详情消失，任务列表重新出现，`data-screen` 回到 `tasks` |
| FD14 | harness 设置对话框出现（`.superagent-panel-shell`），标题含文件夹名字和“设置”，不含“SuperAgent”；任务视图仍在它后面 |
| FD15 | 设置对话框移除，回到同一个文件夹的任务列表，焦点回到“设置”按钮 |

## 约定

- 展开的文件夹路径记在浏览器本地的 `reduction.openCardFolders`。只记展开的，所以新文件夹默认收起。
- 早期版本记的是收起的名单，键为 `reduction_closed_folders`。新版本不再读写它，也不删除它；装回旧版本时，旧的折叠状态原样还在。
- 挂载目录下的原件文件夹另有自己的展开记录 `reduction.openSourceDirectories`，行为与此相同，本次没有改动。
- 键盘操作沿用树形目录的约定：→ 展开或进入，← 收起或回到上层，Enter 和空格等同点击。
- 检查入口：`node dev/checks/plugin/standard/ui/card-directory-folding.mjs`。
- 绑定文件夹行的检查入口：`node dev/checks/plugin/standard/ui/card-directory-workspaces.mjs`。
