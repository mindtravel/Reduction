# 发布到服务器：把文件放进渠道目录，只换清单

发一个版本，就是把几个文件放进服务器上该渠道的目录，再把渠道清单指向它们。你运行一条命令，它自己做完，中途不问任何问题。

手机和电脑上的 Reduction 定期读取渠道清单。清单说最新版本是哪个、文件叫什么、校验和是多少。它们下载文件，核对校验和，一致才安装。

```mermaid
flowchart LR
  Sealed[已封存的版本] ==>|1 上传文件到渠道目录| Files[(渠道目录里的文件)]
  Files ==>|2 服务器上用 sha256sum 核对| Checked[文件完整且只读]
  Checked ==>|3 原子替换清单| Manifest[清单指向新版本]
  Manifest ==>|4 公网读回清单并 HEAD 每个文件| Done[发布完成]
  Manifest -.->|任一步失败| Old[线上仍是旧版本]
```

## 以前为什么要弹窗确认

以前每发一个版本，都要修改一次服务器上下载服务的配置，把这一版的每个文件路径逐个加入允许列表。修改生产服务器的配置是危险动作，所以围绕它加了一圈保护：桌面确认窗口、放在服务器上的路由程序、对配置内容和六个程序文件的摘要比对、带批准人身份的记录。

这些保护都在守同一件事：别让一次发布改坏服务器配置。现在改成“只往目录里放文件”，服务器配置只在切换时改一次，之后发版不再碰它，这圈保护也就不需要了。

## 文件放在哪里

文件和清单放在同一个渠道目录里，清单就在今天被服务的那个位置：

```
<published root>/Reduction/manifest.json                    ← Stable 清单
<published root>/Reduction/Reduction-v1.0.164.apk
<published root>/Reduction/patch-<from>-<to>.bin
<published root>/Reduction/Reduction-Windows-x64-v1.0.164.zip
<published root>/Reduction/release-1.0.164.json
<published root>/Reduction/downloads-contract.json

<published root>/Reduction/beta/manifest.json               ← Beta 清单
<published root>/Reduction/beta/Reduction-v1.0.164.apk
<published root>/Reduction/beta/patch-<from>-<to>.bin
<published root>/Reduction/beta/Reduction-Windows-x64-v1.0.164.zip
<published root>/Reduction/beta/release-1.0.164.json
<published root>/Reduction/beta/downloads-contract.json
```

`<published root>` 就是 `REDUCTION_UPDATE_PUBLIC_DIR`，未设置时取 `REDUCTION_UPDATE_DIR + ".published"`。Stable 的渠道目录是 `<published root>/Reduction`，Beta 是 `<published root>/Reduction/beta`。这与 `android_transport.py` 现在给新 seal 算出的公开目录一致，没有新的路径约定。

渠道目录里只放公开文件，不放私有的暂存或记录。需要保留上一版清单时，放在不对外服务的 `<REDUCTION_UPDATE_DIR>.staging/<channel>/` 里，由 `rollback` 使用。

文件名都带版本号，所以不同版本不会互相覆盖。不可变性由发布器保证，而不是靠目录名：同名文件已经在服务器上时，内容必须等于本次封存的 SHA-256（那就跳过）；不等就拒绝发布（PB01），绝不覆盖。每个文件核对通过后设为只读。

## 清单里的文件名：已安装的客户端接受什么

已安装的 1.0.163 客户端要求文件名是清单的同级文件，不能带目录：

- Android 的 `apk` 必须正好是 `Reduction-v<versionName>.apk`，`patch.apk` 必须正好是 `patch-<fromVersionCode>-<versionCode>.bin`。`platform/android/src/update/UpdateManifest.kt:29-38` 在下载前就拒绝带 `/` 或 `..` 的值。
- 下载地址以清单地址为基准解析：`UpdateClient.downloadFile` 使用 `manifestUrl.resolve(relativePath)`（`platform/android/src/update/UpdateClient.kt:83-85`）。纯文件名就等于“清单的同级文件”。
- 1.0.163 的 beta 构建把清单固定在 `https://ai.7-sunday.com/Reduction/beta/manifest.json`，所以它请求的是 `https://ai.7-sunday.com/Reduction/beta/Reduction-v....apk`，补丁也在同一目录。
- `assetsZip` 没有文件名格式限制，可以带相对路径；整包 APK 和补丁不行。
- Windows 的清单字段不限制文件名，但本仓库的桌面安装入口不从清单地址下载文件：`release.sh install` 使用本机已封存的 ZIP（`dev/release/release.sh:431-525`），ZIP 内的 `release-manifest.json` 在安装包里读取（`platform/windows/windows-release.ps1:44-61`）。手机只通过 SSH 读清单里的 `versionCode` 提醒更新（`platform/android/src/pc/SshPcClient.kt:373-380`）。

结论很直接：清单和它引用的整包、补丁必须是同一目录下的纯文件名。把清单放进按摘要命名的子目录、或用 `../releases/<摘要>/file` 都不行，已安装的客户端在下载前就会拒绝。

## 主机只需要一次性的读取规则

下载服务按下面六个文件名通配提供这些渠道目录，只允许 `GET`/`HEAD`，禁止列目录，其他名字返回 404：

```
Reduction-v*.apk
patch-*-*.bin
Reduction-Windows-x64-v*.zip
release-*.json
downloads-contract.json
manifest.json
```

这条规则是**一次性的主机改动，由人在服务器上执行，不由发布命令执行**，Beta 目录的规则已于 2026-12-06 装好。发布器不假设它存在，每次上传前先用公开的 HEAD 探测（PB01）：`HEAD <channel>/downloads-contract.json` 必须是 200；对 `Reduction-v0.0.0.apk` 发 HEAD 必须是 404，这个名字符合规则、但 0.0.0 永远不会发布，所以它一定不存在。得到别的状态说明规则没装好，发布在上传前拒绝。发布器自己接受的文件名和这条规则完全相同：版本号必须是三段数字。

清单和文件可以不在同一个目录：更新主机从 `<历史根>/beta/` 提供清单，从 `<历史根>.published/Reduction/beta/` 提供文件。发布器把文件放进后者，在前者里原子替换清单；两个目录必须在同一个文件系统上，发布前会核对。

如果以后清单里出现这六种之外的制品名（例如网页资源包），必须同时扩展主机规则和发布器的允许名单；当前发布不产生这类文件，发布器遇到会拒绝。

## 清单、旧文件和回退

渠道清单是唯一可变的指针。切换是“写同目录临时文件，再原子改名”。切换之前旧清单一直是线上值；切换之后读者要么读到完整旧清单，要么读到完整新清单。

必须一直保持可读的文件：

- 每个渠道当前清单引用的全部文件；
- `rollback` 目标（上一版清单）引用的全部文件；
- 渠道的 `verified.json` 指向的版本引用的全部文件。

文件名带版本号，互不覆盖，所以保留旧版本不需要额外操作。发布器不删除旧文件。

## 发布状态机

```mermaid
%%{init: {"layout": "elk"}}%%
stateDiagram-v2
    direction LR
    state "已封存" as Sealed
    state "文件已上传并核对" as Uploaded
    state "清单已切换" as Live
    state "公网已读回" as Verified
    state "上一版清单" as Previous
    [*] --> Sealed
    Sealed --> Sealed: PB01 发布条件不满足
    Sealed --> Uploaded: PB02 上传并在服务器上核对完成
    Uploaded --> Uploaded: PB03 中断后续传或重跑
    Uploaded --> Sealed: PB05 服务器摘要不符，删除临时文件
    Uploaded --> Live: PB04 原子替换清单
    Live --> Verified: PB06 公网读回一致
    Live --> Live: PB07 读回中断，重试沿用已切换清单
    Live --> Previous: PB08 回退到上一版清单
```

| 边 | 判断依据 |
| --- | --- |
| PB01 | 命令在任何上传或切换之前退出，指出未满足的条件：封存内容、同名文件、线上基线或主机读取规则；服务器文件和清单无变化 |
| PB02 | 渠道目录中的文件名、大小和 SHA-256 与封存清单一致；每个文件核对后为只读 |
| PB03 | 再次运行后，已完整的文件不重传；中断留下的临时文件继续用，不会变成公开名字 |
| PB04 | 渠道清单的摘要等于封存的清单摘要；替换前后不存在半个文件 |
| PB05 | 服务器上算出的摘要与封存值不一致时删除该临时文件，渠道清单的摘要与发布前相同 |
| PB06 | 公网取回的清单摘要等于封存值；每个文件的 HEAD 返回 200 且 `Content-Length` 精确等于封存大小 |
| PB07 | 切换后读回中断时，重试读取当前线上清单继续核对，不写回旧清单 |
| PB08 | `rollback` 后渠道清单的摘要等于上一个已发布版本的清单摘要 |

## 发布的四步，以及每一步靠什么保证安全

| 步骤 | 做什么 | 保证 |
| --- | --- | --- |
| 上传 | 把文件传到同一个渠道目录里的临时名字，核对服务器摘要后再改成公开名字 | 半截文件不会以公开名字出现；同名文件只允许跳过，不允许覆盖 |
| 核对 | 在服务器上用自带的 `sha256sum` 计算每个文件的 SHA-256，与封存值比较 | 不一致就删掉临时文件并停下，清单没有动过，用户看不到这次发布 |
| 切换 | 把清单写到同目录临时文件，先备份旧清单，再原子改名替换 | 用户读到的要么是旧清单，要么是完整的新清单 |
| 读回 | 从公网读清单，核对摘要；对每个文件发 HEAD，核对状态码和精确长度 | 确认用户实际访问到的就是刚发布的内容；失败时会说可以 `rollback` |

以前的读回是把几百兆的安装包从公网完整下载一遍再算校验和。校验和现在在服务器上算，公网只确认文件可访问、长度正确，这一步从几分钟变成几秒。

## 谁决定发布

运行命令的人。`publish` 发到 Beta，`promote` 把一个已在 Beta 的版本发到 Stable。命令开始前检查条件，条件满足就一直做完；不满足就在开始前拒绝，并说明是哪一条：

| 条件 | 说明 |
| --- | --- |
| 这份源码通过了门禁，Windows 检查回执齐全 | 回执绑定源码摘要和安装包摘要 |
| 版本号和构建号都高于该渠道线上的版本 | 防止回退 |
| 个人库与用户文件的格式规则满足 | 待发布版本写出的格式，Stable 必须读得懂，见[用户文件](../runtime/user-files.md) |
| `promote`：这个版本已在 Beta，且源码摘要相同 | Stable 发的就是 Beta 上那一份源码 |
| 这个版本没有被标记为有问题 | 见下 |

没有确认窗口，没有批准记录。想阻止某个版本晋级到 Stable，运行 `release.sh hold X.Y.Z`，它在该版本的封存上写一个标记，之后 `promote` 拒绝它。

## 出了问题怎么退

```
release.sh rollback beta      清单指回上一个已发布的版本
```

切换新清单时，发布器先把当时的旧清单备份到 `<REDUCTION_UPDATE_DIR>.staging/<channel>/manifest.previous.json`。`rollback` 把这个备份改名回渠道目录的 `manifest.json`。上一版的文件还在原处，所以回退只是换一个清单文件，几秒钟。手机不能降级安装，所以回退的作用是让还没更新的设备不再拿到有问题的版本；已经更新的设备要等修复版。

## 从旧做法迁移

已经发布的版本和它们的下载地址保持不变：旧清单里的旧路径继续有效，服务器上现有的逐文件规则原样保留，只是不再新增。旧 seal 仍由原来的路由程序读取和核对，`verify` 继续通过；本任务不改写历史。

切换发布器由本机设置 `REDUCTION_UPDATE_PUBLISH=files` 控制：有它时新 seal 走“只放文件”的发布器，没有它时完全走原来的路径。这个设置只用于切换期，等旧 seal 不再需要重新核对后，和旧路由代码一起删除。

主机的一次性改动有两件，都由人在服务器上执行：

1. 确认 Stable 和 Beta 两个渠道目录由上面的六种文件名规则提供（Beta 还没有装好）。
2. 确认两个渠道目录里的 `downloads-contract.json` 已在服务中并返回 200。

迁移之后可以删除的：桌面确认窗口、批准记录及其在五个模块中的校验、服务器上的路由程序和它的六个文件、配置摘要与路由程序摘要两个本机设置、发布前的路由预览，以及 `REDUCTION_UPDATE_PUBLISH` 这个切换设置。要等没有任何旧 seal 需要重新核对后再删；本任务只列出，不删除。

## 实现约定

- 新模块 `dev/release/publish_files.py` 只通过一个很小的主机接口工作：在主机上运行命令、把本地文件拷到主机、从公网 GET 一个 URL、对 URL 发 HEAD。测试用本地目录假实现，因此不需要 SSH、真实主机或网络。
- 上传和核对通过已有的 SSH 通道。核对用服务器自带的 `sha256sum`，不在服务器上放置我们的程序。
- 上传先写同目录里的临时名字，摘要匹配后才改名成公开名字；核对后设为只读。
- 清单替换使用同一文件系统内的改名，并在渠道锁内先比较线上摘要。
- 清理旧版本文件是单独的命令，不在发布中进行；被任一渠道清单、`rollback` 备份或 `verified.json` 引用的文件不可清理。
