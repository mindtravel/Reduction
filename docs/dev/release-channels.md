# 三个版本：预览、Beta、Stable

你在同一台电脑和同一部手机上同时装着三个 Reduction。它们各有各的图标、各有各的数据文件，谁更新、谁出问题都不影响另外两个。

- **预览**：刚做出来的东西，只在你自己机器上构建和运行，不封存也不更新。
- **Beta**：你每天用的那个。`ship beta X.Y.Z` 会准备、封存并装到本机。
- **Stable**：你的退路。它只在你明确运行 `ship stable X.Y.Z` 时更新，不会跟着 Beta 自动变。

Beta 出问题时，你不需要切换或重装任何东西：打开旁边的 Stable 继续用。它没有被这次更新碰过。

```mermaid
flowchart LR
  Source[源码] ==>|ship beta| Beta[Beta<br/>本机安装]
  Source ==>|ship stable| Stable[Stable<br/>本机安装]
  Source -.->|本机构建| Preview[预览<br/>不封存]
```

## 三个版本怎样互不影响

| | 预览 | Beta | Stable |
| --- | --- | --- | --- |
| Android 包名后缀 | `.internal` | `.beta` | 无 |
| Windows 安装目录 | `Reduction-internal` | `Reduction-beta` | `Reduction` |
| 手机更新目录 | 无 | `updates/beta/` | `updates/stable/` |
| 个人库 | 从 Beta 复制的快照，不参与同步 | 你的真实个人库 | 同一个个人库，经同步保持一致 |

Beta 与 Stable 是同一个个人库的两个副本，像手机和电脑一样靠同步保持一致。各自的数据库文件是分开的：Beta 把自己的文件写坏了，Stable 的文件不受影响。预览不接入同步，用一份从 Beta 复制的快照。

## 发布只有一条本地路径

```
release.sh ship beta X.Y.Z      验收当前源码，准备并装到 Beta
release.sh ship stable X.Y.Z    验收当前源码，准备并装到 Stable
```

目的地在电脑上，不在服务器。`install` 成功后，这一版的手机文件进入该渠道的更新目录，手机下次连上电脑时取走。没有上传、公网读回、`promote` 或 `rollback`。

## 退路成立的条件：Stable 先学会读

个人库有格式版本，同步协议也有。程序遇到自己不认识的版本会拒绝打开。所以如果 Beta 先把格式升了级，Stable 就读不了 Beta 同步过来的数据，退路也就断了。

格式变更因此分两步发布：

```mermaid
flowchart LR
  A[版本 N<br/>读 v3 和 v4，写 v3] ==>|先到 Stable| B[Stable 能读 v4]
  B ==> C[版本 N+1<br/>开始写 v4]
```

1. 先发一个能读新旧两种格式、但仍写旧格式的版本，并让它到达 Stable。
2. Stable 也是这个版本之后，下一个版本才开始写新格式。

发布工具强制这条规则：准备 Beta 版本时比较待发布版本**写出**的格式版本与当前 Stable **能读**的最高版本，前者更高就在任何构建之前拒绝，并列出是哪个文件。

## 两边都出问题时

并排安装挡不住一种情况：问题潜伏到 Stable 也更新之后才出现，这时两个版本都是有问题的版本。为此还有两层：

- **退回上一版**。Windows 安装保留上一个版本的完整目录，可以从设置里退回。Android 不允许降级安装，所以手机上的退路只有并排的另一个应用。
- **个人库快照**。每天保留一份，留最近若干天。新版本把内容写错并且已经同步出去时，可以回到某一天。

## 实现约定

- 渠道名对外只有 `beta` 与 `stable`；`internal` 只表示本机预览的打包参数。
- 构建号各自递增且全局不重复。封存记录在 `~/.local/state/reduction/channels/<channel>/<version>/`。
- 格式版本从源码里的声明读出，不另外登记（`dev/release/formats.py`）。封存的 Stable 源码缺失时拒绝准备 Beta，不当作通过。
- 已发布的历史封存保持不变，现有安装的更新地址不再由发版命令改写。
