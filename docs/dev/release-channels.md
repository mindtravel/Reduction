# 两个版本：预览与 Beta

发布渠道只有 Beta 一个。Stable 已于 2026-12 退役，它的封存件归档在发布机的 `C:\Users\mindtravel\tools\stable-archive\`，发布工具不再读写它。

- **预览**：刚做出来的东西，只在你自己机器上构建和运行，不封存也不更新。
- **Beta**：你每天用的那个。`ship beta X.Y.Z` 会准备、封存并装到本机。

```mermaid
flowchart LR
  Source[源码] ==>|ship beta| Beta[Beta<br/>本机安装]
  Source -.->|本机构建| Preview[预览<br/>不封存]
```

## 两个版本怎样互不影响

| | 预览 | Beta |
| --- | --- | --- |
| Windows 安装目录 | `Reduction-internal` | `Reduction-beta` |
| 手机更新目录 | 无 | `updates/beta/` |
| 个人库 | 从 Beta 复制的快照，不参与同步 | 你的真实个人库 |

## 发布只有一条本地路径

```
release.sh ship beta X.Y.Z      验收当前源码，准备并装到 Beta
```

目的地在电脑上，不在服务器。`install` 成功后，这一版的手机文件进入更新目录，手机下次连上电脑时取走。没有上传、公网读回、`promote` 或 `rollback`。`ship` 结束时自动清理发布状态目录：旧候选、快速候选、过期失败记录和日志按 `dev/release/state_retention.py` 的规则删除，任何封存和 `beta/latest.json` 指向的候选都保留。

## 出问题时

- **退回上一版**。Windows 安装保留上一个版本的完整目录，可以从设置里退回；也可以用 `release.sh install beta 上一版本` 装回上一个封存版。Android 不允许降级安装。
- **个人库快照**。每天保留一份，留最近若干天。新版本把内容写错并且已经同步出去时，可以回到某一天。

格式升级仍应分两步：先发一个能读新旧两种格式、仍写旧格式的版本，下一版才开始写新格式，这样退回上一版后仍读得了数据。发布工具不再自动比较格式版本。

## 实现约定

- 渠道名只有 `beta`；`internal` 只表示本机预览的打包参数。
- 版本号与构建号以 Beta 封存记录为准：下一版是最新封存版本的下一个补丁号，构建号高于所有封存。封存记录在 `~/.local/state/reduction/channels/beta/<version>/`。源码里没有版本文件；本机直接构建时版本是 `0.0.0`。
- 已发布的历史封存保持不变，现有安装的更新地址不再由发版命令改写。
