# Windows 执行者在真实文件夹里原地干活

你在设置里授权“实验室”以后，Windows 上的执行者不再先把整个“实验室”复制到临时目录。它第一次接到命令时，给“实验室”这个路径一个固定的沙箱身份，只在这一个文件夹（以及工单写明的工作区）上加可继承的读写权限，然后直接在真实文件夹里运行命令。你改了文件、执行者写了文件，都是同一份，不回写、不比对。

这样做解决的是最普通的一种情况：你的源码目录有几万个文件、里面还有链接。旧做法在命令开始前就试图把所有文件复制一遍并拒绝链接，于是工单只得到“执行环境没能启动”。现在复制这一步没有了，链接保持原样；链接指向的未授权位置仍然读不到，因为权限只加在工单写明的文件夹上。

```mermaid
flowchart LR
  U["你在设置里授权文件夹"] ==> I["按工作区路径确定稳定身份"]
  I ==> A["只给工单写明的文件夹加权限\n私有目录保持不可见"]
  A ==> R["命令直接在真实文件夹里执行"]
  R ==> D["结果就是你的文件本身\n没有复制、比对、回写"]
  A -.-> X["设置一改就撤销或降级\n不需要等下一条命令"]
  R -.-> C["取消命令\n结束整棵进程树"]
```

## 身份和权限

- 一个工作区路径只对应一个 AppContainer 身份。身份名由规范化的路径散列成固定 GUID，再交给 `ReductionWorkspace.exe` 创建或复用。同一路径的下一条命令拿到同一个 SID，不再每条命令新建。
- 第一次给某个文件夹加权限时，系统会遍历它的现有内容；之后只要根上的权限没有变化就跳过，不再遍历。大目录只在第一次授权时付出一次成本。
- 工单写明可写就加修改权限，写明只读就加读取和执行权限；没写进工单的授权文件夹不加权限。
- 固定名字 `/workspace`、`/work`、`/input`、`/workspace-also/<名>` 由私有目录里的 junction 提供，盘符指向这棵私有树。这样命令看到的名字和 Linux 一致，又不用读取宿主祖先目录。
- 位于授权文件夹内部的私有目录（应用自己的数据、工单输入、临时暂存）不靠改它自己的 ACL：含这类目录的授权根不拿整根可继承权限，根只拿到不向下继承的权限，一级子项各自授权，含受保护目录的那一支跳过。受保护目录保持它从用户目录继承来的条目，SYSTEM、Administrators 等不被删。
- 设置变化时（`DesktopSuperAgent.refresh` 这个唤醒点）立即按现有清单撤销不再授权的根、把降级的根改成只读；应用启动时也对清单对账一次。取消授权的工作区连同它的 AppContainer profile 一起删除，不需要等下一条命令。应用自己的私有目录若不在授权工作区里，仍可按应用需要收紧。
- Windows 11 26100 上，带 `PROCESS_CREATION_ALL_APPLICATION_PACKAGES_OPT_OUT` 的受限进程无法再创建子进程，`sh` 会报 `unable to spawn shell`。这里去掉这个策略，让脚本里的每一条命令都能执行；沙箱仍然没有网络能力，回环请求到不了服务端。

## 状态

```mermaid
stateDiagram-v2
  direction LR
  state "未授权" as Absent
  state "已授权" as Granted
  state "只读" as ReadOnly
  state "执行中" as Running
  state "已撤销" as Revoked
  state "文件夹不存在" as Missing
  state "已拒绝" as Refused
  [*] --> Absent
  Absent --> Granted: WW01 首次授权
  Granted --> Running: WW02 开始命令
  ReadOnly --> Running: WW03 只读命令开始
  Running --> Granted: WW04 命令结束
  Running --> Granted: WW05 取消并确认进程树退出
  Granted --> Granted: WW06 再次命令复用权限
  Granted --> ReadOnly: WW07 改为只读
  ReadOnly --> Granted: WW08 改回可写
  Granted --> Revoked: WW09 取消文件夹授权
  ReadOnly --> Revoked: WW10 取消只读文件夹授权
  Absent --> Missing: WW11 文件夹已不存在
  Granted --> Missing: WW12 命令前发现文件夹已不存在
  Absent --> Refused: WW13 授权中途失败
  Granted --> Refused: WW14 授权中途失败
  Missing --> Granted: WW16 文件夹恢复后重新授权
  Refused --> Granted: WW17 修复后重新授权
  Revoked --> Granted: WW15 重新授权
```

| 边 | 能区分结果的证据 |
| --- | --- |
| WW01 | 真实文件夹的 ACL 出现该工作区身份的可继承条目；命令看到 `/workspace` 的内容等于硬盘上的内容；没有临时副本目录 |
| WW02 | 命令的进程树在真实文件夹里运行；写入直接出现在硬盘上的同一路径 |
| WW03 | 只读工作区的命令能读不能写；写入尝试失败，原文件字节不变 |
| WW04 | 助手进程退出就是进程树已退出（作业对象 `KillOnClose`）；工作区的权限保持，下一次命令不再遍历整个目录 |
| WW05 | 宿主按 PID 结束助手，作业对象收掉整棵树；记录的 PID 全部不再存活；取消前已写出的字节保留（原地执行不回滚）；宿主先关 stdin 让助手自行收树释放盘符，做不到再强杀 |
| WW06 | 第二次命令没有重新创建身份；根目录的 ACL 条目同一条；大目录的第二次启动时间不随目录大小增长 |
| WW07 | 把同一个工作区改成只读后，设置变化的对账立即把 ACL 的可写条目变成读取和执行；随后写入失败 |
| WW08 | 改回可写后，ACL 恢复修改权限；随后写入成功 |
| WW09 | 删除该文件夹的授权后，设置变化的唤醒点立即撤销它的 ACL 和 profile，不需要下一条命令；再按真实路径读取会被拒绝 |
| WW10 | 只读文件夹撤销后同样立即不再有该身份的任何权限和 profile |
| WW11 | 文件夹不存在的授权请求得到拒绝，并写明“文件夹已不存在”；没有启动命令 |
| WW12 | 已经授权过的文件夹被删除后再命令，助手以保留退出码 125 退出，stderr 写一行 `{"stage":"prepare",…}` 并带原路径；没有命令进程 |
| WW13 | 授权写入失败时，工单的 detail 带结构化准备失败的 `message` 和 `path`，而不是 JSON 解析错误 |
| WW14 | 同上；失败发生在命令启动前，没有命令进程，助手自身的 PID 已退出 |
| WW15 | 重新授权后 ACL 重新出现，命令恢复可执行 |
| WW16 | 文件夹重新出现并再次授权后，命令照常启动 |
| WW17 | 修复授权失败的原因后，下一次命令重新授权成功 |

## 实现约定

- 权限的添加和撤销都在可信的 `ReductionWorkspace.exe`（C#）里完成。宿主只表达“身份、文件夹、读或写”，不读写授权清单；`workspace_command.py` 只保留 Git 稀疏元数据校验。
- 每个身份在应用自己的状态目录里保存一份授权清单（工作区路径、根目录和可写标志）。设置变化和启动时由对账收口：`reconcile` 按当前授权撤销清单里不再出现的根、把降级的根改到新级别，并删除整个工作区都不再授权时的 profile。清单仍是唯一记录被加过条目的地方。
- 撤销一个根时用递归方式清掉它下面已经物化的条目；只撤销根上的条目会留下子文件的旧权限。
- 受保护目录不再做收回继承；含它的根按一级子项授权并跳过那一支，受保护目录保留原本的用户继承条目。
- Git 校验保留为单独的 `workspace_command.py` 模块（`GitMetadataMount`）：链接工作区的 `.git` 文件可能指向授权根之外的绝对 `gitdir`/`commondir`，只有把少量元数据复制到私有视图并改写成相对路径，才能在不读取项目正文的情况下验证凭据配置。工作区正文本身不再复制、比对或回写。
- 助手在“还没运行命令就失败”时用保留退出码 125，并在 stderr 按字节写一行 `{"stage":"prepare","code","message","path"}`；宿主只在 stderr 末行是这条且 `stage=="prepare"` 时判“未启动”。命令自己的 125 不会混淆。

## 验收

`dev/checks/platform/windows/native-workspace-command.py` 保留 ACL、Git 和策略用例（稳定身份、撤销、降级、只读、排除、链接、取消、回环隔离）；Shell 成功/非零/超时/取消/大目录和卡片回调由 `HostCommandContract.java` 覆盖，并在整个套件前后核对 `reduction.workspace.*` profile 数量不增加。状态图由 `dev/checks/plugin/harness/superagent/windows-workspace.mjs` 读取并核对可达性；Windows 上的检查使用仓库固定的 Windows Python 和打包的 shell 目录实际运行。
