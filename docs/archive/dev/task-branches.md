# 一个任务一份副本，主干始终能构建

三个任务同时在改代码，其中一个写到一半、测试还编译不过。这时想把另一处已经做好的改动装进自用版，结果整个工程构建失败。原因是所有人都在同一个目录里干活：半成品挡住了所有人，也分不清哪个改动是谁的。

现在的做法是每个任务在自己的副本里做，验收通过才合进主干：

```sh
node dev/workflow/task.mjs start 42-tool-errors      # 从主干开一份副本和一条任务分支
# 把任务派进这份副本；在里面随便改、随便构建
node dev/workflow/task.mjs status                    # 现在有哪些任务，各自相对主干改了什么
node dev/workflow/task.mjs land 42-tool-errors       # 验收通过后合进主干，删掉副本和分支
node dev/workflow/task.mjs drop 42-tool-errors       # 不要了：删掉副本和分支，主干不受影响
```

主干上任何时候都能出预览和自用版，不用等别的任务。

```mermaid
flowchart LR
  P[preview 主干<br/>始终能构建] ==>|start| T[task/42-tool-errors<br/>独立副本]
  T ==>|验收通过 land| P
  T -.不要了 drop.-> X[删除]
  P ==> S[预览 / 自用版]
  P ==>|发版| M[main]
```

## 分支只有三种

| 分支 | 是什么 | 谁往里写 |
| --- | --- | --- |
| `main` | 发过版的代码 | 只有发版流程 |
| `preview` | 主干。验收过的才进；预览和自用版从这里出 | 只有 `land` |
| `task/<编号>-<名字>` | 一个任务一条，合进主干后立刻删除 | 做这个任务的人或模型 |

没有长期存在的功能分支。一条任务分支活过一两天还没合，要么拆小，要么丢掉重来。

## 一个任务的状态

```mermaid
stateDiagram-v2
    direction LR
    state "未开始" as Absent
    state "进行中" as Open
    state "已合入主干" as Landed
    state "已丢弃" as Dropped
    state "主干有未提交改动" as DirtyTrunk
    state "任务有未提交改动" as DirtyTask
    state "与主干冲突" as Conflict
    [*] --> Absent
    Absent --> Open: TB01 start
    Absent --> DirtyTrunk: TB02 start 时主干有未提交改动
    Open --> Landed: TB03 land 且合并干净
    Open --> DirtyTask: TB04 land 时任务副本有未提交改动
    Open --> Conflict: TB05 land 时与主干冲突
    Open --> Dropped: TB06 drop
    DirtyTask --> Open: TB07 提交或放弃那些改动
    Conflict --> Open: TB08 在任务副本里合入主干并解决冲突
    DirtyTrunk --> Absent: TB09 主干清理干净
    Landed --> [*]
    Dropped --> [*]
```

| 边 | 从什么实际证据判断 |
| --- | --- |
| TB01 | 出现任务分支，指向主干当时的提交；出现副本目录，内容与主干一致 |
| TB02 | 没有出现任务分支和副本；命令说明主干哪些文件未提交 |
| TB03 | 主干的提交历史里出现一个合并提交，其内容包含任务分支的全部改动；任务分支和副本已不存在 |
| TB04 | 主干没有变化；任务分支和副本都还在；命令列出未提交的文件 |
| TB05 | 主干没有变化、工作区干净；任务分支和副本都还在；命令列出冲突的文件 |
| TB06 | 任务分支和副本已不存在；主干没有变化 |
| TB07、TB08、TB09 | 再次执行原命令时不再报这一项 |

## 约定

- **主干不直接改。** 在主干目录里只做三件事：`land`、出预览或自用版、发版。连改一行文档也开任务。这样主干目录的工作区永远是干净的，随时能构建。
- **验收在任务副本里做。** 合进主干之前，在任务副本里跑完该跑的检查。`land` 不替你跑测试，它只保证合并是干净的；要跑什么见一键测试入口。
- **冲突在任务副本里解决。** `land` 遇到冲突就停下并恢复主干原状。到任务副本里把主干合进来、解决冲突、重新验收，再 `land`。
- **`land` 用合并提交。** 主干历史里看得出每个任务是哪一批提交，要回退一个任务就回退那一个合并。
- **副本放在仓库外面**，位置在 `dev/local/workflow.json` 里指定（不入库），默认是仓库旁边的 `Reduction-tasks/`。副本各自构建，互不影响，也各占一份磁盘；任务结束即删。
- **`drop` 会丢掉没合入的工作。** 任务分支上有主干没有的提交时，它先列出来并要求加 `--discard` 才执行。
- **不动别人的副本。** 这些命令只处理由 `start` 建出来的 `task/` 分支和对应副本。

## 检查

`node --test dev/checks/dev/workflow/task.test.mjs` 在临时仓库里用真实的 git 走这张图的每一条边。
