# 三个版本：预览、Beta、Stable

你在同一台电脑和同一部手机上同时装着三个 Reduction。它们各有各的图标、各有各的数据文件，谁更新、谁出问题都不影响另外两个。

- **预览**：刚做出来的东西，只在你自己的机器上，不发到服务器。它可能会坏。
- **Beta**：你每天用的那个。每次发版自动更新。
- **Stable**：你的退路，也是别人装的那个。只有运行 `promote` 之后，它才跟上 Beta。

Beta 出问题时，你不需要切换或重装任何东西：打开旁边的 Stable 继续用。它没有被这次更新碰过。

```mermaid
flowchart LR
  Source[源码] ==>|验收一次| Verified[已验收的源码]
  Verified ==>|publish| Beta[Beta<br/>自动更新]
  Beta ==>|运行 promote| Stable[Stable<br/>自动更新]
  Source -.->|本机构建| Preview[预览<br/>不上传]
```

## 三个版本怎样互不影响

| | 预览 | Beta | Stable |
| --- | --- | --- | --- |
| Android 包名后缀 | `.internal` | `.beta` | 无 |
| Windows 安装目录 | `Reduction-internal` | `Reduction-beta` | `Reduction` |
| 更新地址 | 无 | `beta/manifest.json` | `manifest.json` |
| 个人库 | 从 Beta 复制的快照，不参与同步 | 你的真实个人库 | 同一个个人库，经同步保持一致 |

Beta 与 Stable 是同一个个人库的两个副本，像手机和电脑一样靠同步保持一致。各自的数据库文件是分开的：Beta 把自己的文件写坏了，Stable 的文件不受影响。

预览不接入同步。它用一份从 Beta 复制的快照，所以无论它怎样出错，都碰不到真实数据。

## 发布只有两个动作

```
release.sh publish X.Y.Z      验收当前源码，发到 Beta
release.sh promote X.Y.Z      把同一份已验收的源码发到 Stable
```

同一份源码只验收一次。`promote` 用已验收的那份冻结源码按 Stable 的参数重新打包、签名、上传；它与 Beta 包只差渠道名、版本构建号和更新地址。打包后做一次快速自检：包能安装、能启动、渠道与版本正确。

运行 `promote` 就是晋级决定，命令不再弹窗询问。它在开始前输出：

| 显示内容 | 为什么 |
| --- | --- |
| 这个版本在 Beta 已经多少天 | 让你判断观察够不够 |
| 相对当前 Stable 的改动摘要 | 知道这次带上了什么 |
| 个人库与同步协议的格式版本 | 见下一节；不兼容时直接拒绝，不靠记忆 |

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

并排安装挡不住一种情况：问题潜伏到你 `promote` 之后才出现，这时两个版本都是有问题的版本。为此还有两层：

- **退回上一版**。Windows 安装保留上一个版本的完整目录，可以从设置里退回。Android 不允许降级安装，所以手机上的退路只有并排的另一个应用。
- **个人库快照**。每天保留一份，留最近若干天。新版本把内容写错并且已经同步出去时，可以回到某一天。

## 状态与转换

```mermaid
%%{init: {"layout": "elk"}}%%
stateDiagram-v2
    direction LR
    state "仅源码" as Source
    state "已验收" as Verified
    state "Beta 已发布" as Beta
    state "Stable 已发布" as Stable
    [*] --> Source
    Source --> Verified: CH01 验收通过
    Source --> Source: CH02 验收失败，可只重跑失败项
    Verified --> Beta: CH03 publish
    Verified --> Verified: CH04 格式规则拒绝
    Beta --> Stable: CH05 运行 promote
    Beta --> Beta: CH06 版本被标记暂缓，或兼容性检查拒绝
    Beta --> Source: CH07 标记此版本有问题，不再可晋级
```

| 边 | 判断依据 |
| --- | --- |
| CH01 | 门禁回执与全部 Windows 检查回执都对应这份冻结源码 |
| CH02 | 至少一项没有有效回执；已有回执保留 |
| CH03 | 公网 Beta 清单的摘要、版本、构建号、APK 摘要与封存一致 |
| CH04 | 待发布版本写出的格式版本高于 Stable 能读的最高版本 |
| CH05 | 确认记录与封存一致；公网 Stable 清单回读一致；所用源码摘要等于该 Beta 版本的源码摘要 |
| CH06 | Stable 清单未变 |
| CH07 | 该版本的封存带有"不可晋级"标记，`promote` 拒绝 |

## 不再存在的

- **Trial 渠道与 24 小时观察期**。晋级靠运行 `promote`，等多久由运行它的人决定。
- **预览作为发布渠道**。它不封存、不上传，只是本机构建。
- **每个渠道各自重新完整验收**。验收对象是源码；渠道包只做快速自检。

## 实现约定

- 渠道名对外只有 `beta` 与 `stable`；`internal` 只表示本机预览的打包参数。
- 一个版本号在 Beta 与 Stable 中是同一份源码。构建号仍各自递增且全局不重复。
- 两个数字都从源码里的声明读出，不另外登记：发布工具读取待发布版本的冻结源码和本机封存的 Stable 源码（`dev/release/formats.py`）。个人库读它的格式版本；每个用户文件读它声明的"写哪一版、能读到哪一版"。Stable 的源码早于这些声明时，按"用户文件只读得懂第 1 版"处理。封存的 Stable 源码缺失时拒绝发布，不当作通过。
- 已发布的 Beta 与 Stable 历史封存保持不变，现有安装的更新地址不变。
