# 桌面开发预览

固定配置 `desktop-snapshot` 从当前桌面安装记录读取数据和配置目录。每次显式启动预览都会生成新的本地快照。快照保留桌面的模型选择和地址，清空导入的模型密钥和语音密钥。DeepSeek 官方接口使用前一个预览设置中保存的替换密钥。第三方地址只沿用同一预览角色在相同地址保存的凭据。

浏览器编辑写入当前快照。再次启动时，桌面新数据进入下一个快照，旧预览目录保留在 `%LOCALAPPDATA%/ReductionDevPreview`。在当前会话中刷新浏览器或修改源码，会继续使用当前快照。

## 日常入口

从预览工作树根目录运行同一条命令。固定配置每次调用都从正式桌面同步，正在运行的预览也可使用同一命令。新副本准备完成后切换到原端口。只查看状态可用 `--action status`。

```powershell
node dev/maintenance/desktop-preview.mjs
```

预览固定使用 `http://127.0.0.1:18881/`。前端源码保存后，已打开的页面自动刷新。Kotlin 改动触发 Windows 原生 Gradle 构建；构建成功后，监督进程等待原 JVM 退出，再用原端口和原数据目录加载新分发。构建日志位于 `%LOCALAPPDATA%/ReductionDevPreview/preview.log`。

本机需要 Node、npm、Windows JDK 17 和项目所需的 Android SDK。启动器默认使用脚本所在的工作树，也支持用 `--source <项目工作树>` 显式选择。可用 `--action status` 查看当前运行实例的地址、工作树和构建状态。已有安装使用 `current-import-profile.txt` 指定的预览库。

准备新的空库或导入时，使用同一入口的 `--action init` 或 `--action import`，通过 `--profile <新名称>` 指定目标。可用 `--distribution` 指定包含 DesktopPreviewProfile 的预览分发。

替换密钥保存在预览的「设置 → 助手模型 → DeepSeek」里。修改或清空后，下次启动沿用新的保存值。当前桌面的密钥和 OpenCode 的登录文件均无需修改。

## 导入和启动

~~~mermaid
stateDiagram-v2
    state "原预览可用" as Active
    state "只读快照已打开" as Snapshot
    state "新配置已验真" as Verified
    state "新预览已就绪" as Ready
    [*] --> Active
    Active --> Snapshot: DP01 选定来源和新配置
    Snapshot --> Verified: DP02 导入设置、卡片和附件
    Snapshot --> Active: DP03 快照或导入失败
    Verified --> Ready: DP04 启动并读回
    Verified --> Active: DP05 启动或读回失败
    Ready --> Active: DP06 回到原配置
~~~

| 编号 | 验收证据 |
| --- | --- |
| DP01 | 用 SQLite 在线备份读取已提交状态，包含 WAL 中的已提交写入。源库保持可读写，目标和源库路径与库身份不同。 |
| DP02 | 通过个人库接口写入卡片，验证正文、稳定卡片 ID 和附件 SHA-256。通过设置接口重新封装模型凭据。临时目录完成后原子提交，重复目标名明确报错。 |
| DP03 | 模拟源库格式不支持、附件缺失和凭据无法读回。已有预览仍可读，失败的配置不会被当作可启动配置。 |
| DP04 | 用新配置启动真实后端，从浏览器读回卡片目录和设置。并行打开正式库和预览库，在预览中编辑一张测试卡后，仅预览的持久化结果发生变化。 |
| DP05 | 模拟端口占用或启动失败，核对旧配置的数据和进程仍可用。 |
| DP06 | 打开原配置后读回之前的内容，新配置的修改继续保存在其自己的库内。 |

Windows 使用当前用户的 DPAPI 读取来源凭据，由目标配置生成自己的受保护密钥。导入由本机进程处理，回执只记录版本、数据范围、计数和阶段结果。发布使用自己的候选和验证流程。
