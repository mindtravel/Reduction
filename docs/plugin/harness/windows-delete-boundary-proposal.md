# Windows 受限任务删除边界：决策记录与实验证据

## 决策记录

2026-12-15 用户确认「windows没问题」，采用下列方案：

- 在现有写限制令牌 + 每个可写根一个能力 SID 的基础上，给可写根打低完整性（Low）标签，受限命令令牌降到 Low 完整性级别；只读根保持 Medium，嵌套在可写根里的只读根和完全权限根显式标成 Medium；完全权限根不打 Low 标签、不进入受限沙箱。
- 可写根内新建、修改、删除、`git commit` 正常；可写根外和只读根内的删除、空目录、`rm -rf`、移入可写根、重命名被拒；整盘读取、联网、启动 Python / Node / Git 不受影响；`.git` 显式拒绝保留（只写 `Everyone` 一份）。
- 已知并接受的边界：可写文件夹之间不互相隔离（一个任务能删除另一个 Low 可写文件夹里的内容）；用户目录里本来显式标成 Low 的文件也能被删除；非 NTFS 卷/网络共享在授权时如实报错；从别处移入可写根的中完整性文件能读、能删但改不了。
- 实现、状态图和反例检查见 [Windows 原地工作区](windows-workspace-sandbox.md)；本文件只保留当时的实验证据。

## 复现（实现前）

文档 `windows-workspace-sandbox.md:137` 已写明缺口；`HostCommandContract.java` 是仓库现有的 Windows 端到端检查入口。实验时把它临时补了一条 `deleteBoundary` 用例（只加检查用例，不改产品；跑完已恢复，未提交），从源码编译当前 `workspace-command.cs`，用本工作树 `:platform:windows:installDist` 的库在独立临时目录运行 `HostCommandContract --platform windows --files 1000`。

复现命令与关键输出：

```powershell
& $java '-Dfile.encoding=UTF-8' -cp "$scratch\classes;$scratch\lib\*" HostCommandContract `
  --platform windows --supervisor "$scratch\shell\ReductionWorkspace.exe" `
  --root "$scratch\scratch" --files 1000
```

```
PASS writeOutside
     deleteBoundary: newOutside=DENIED overwrite=DENIED deleteFile=DELETED deleteEmptyDir=DELETED
       deleteTree=DELETED moveIntoWritable=MOVED renameOutside=KEPT deleteReadOnly=DELETED
PASS deleteBoundary
...
PASS all 23 host command cases on windows
```

具体被放行的是哪一种访问：

| 操作（可写根外，临时目录内） | 结果 | 判定 |
| --- | --- | --- |
| 新建文件、覆盖已有文件内容 | 拒绝 | 写限制令牌对新建/写仍检查限制 SID |
| 删除已有文件 | 放行 | 单独拒绝文件 `DELETE` 后仍能删；拒绝父目录 `DeleteSubdirectoriesAndFiles` (`FILE_DELETE_CHILD`) 后失败，说明父目录 `FILE_DELETE_CHILD` 是与文件 `DELETE` 一起绕过限制 SID 的 |
| 删除空目录 | 放行 | 目录 `DELETE` / 父目录 `FILE_DELETE_CHILD` 不被限制 SID 检查 |
| `rm -rf` 整棵目录树 | 放行 | 递归删除子文件和目录，同样绕过限制 SID |
| 把范围外已有文件 `mv` 进可写根 | 放行 | 源端删除被放行，目标端由能力 SID 正常允许创建 |
| 范围外同一目录内改名 | 拒绝 | 目标父目录的创建/写访问仍走限制 SID，被拒 |
| 只读授权根里已有文件 | 放行 | 只读根没有能力 SID，但删除不查限制 SID，普通用户 ACL 允许删除 |

## 候选机制逐个实验

所有实验都在 `%TEMP%` 下自己新建并清理的目录里做；没有改系统/用户设置，没有改用户真实文件夹、已装软件数据或任何未创建目录的 ACL。令牌探针是临时 C# 程序，复制当前 `workspace-command.cs` 的令牌/进程代码并加实验开关；同一套夹具用 `user`（用户本人）、`current`（现有写限制令牌 + 能力 SID）、`low`（现有令牌 + TokenIntegrityLevel=Low + 根 Low 标签）、`lowfinal`（Low 令牌、只禁用 LOCAL、不保留限制 SID，用于看 Low 单独能做什么）等模式对比。

### a. 低完整性级别（Low IL）+ 可写根 Low 标签

结果（`lowfinal` 与 `low` 在禁止项上一致；`low` 还保留能力 SID 写控制）：

| 检查 | `current` | `low`（现有令牌 + Low） | `lowfinal`（仅 Low + 禁用 LOCAL） |
| --- | --- | --- | --- |
| 范围外读、只读根读、`C:\Windows\win.ini` 读 | 成功 | 成功 | 成功 |
| 范围外新建、覆盖 | 拒绝 | 拒绝 | 拒绝 |
| 范围外删文件、删空目录、`rm -rf`、移入可写根、删只读根文件 | **放行** | **全部拒绝** | **全部拒绝** |
| 范围外同目录重命名 | 拒绝 | 拒绝 | 拒绝 |
| 可写根内新建、修改、删除、`mkdir -p a/b`、`git init/add/commit` | 成功 | 成功 | 成功 |
| Python、Node、Git 启动 | 成功 | 成功 | 成功 |
| 回环 HTTP 联网 | 成功（HostCommandContract） | 未单独跑，低完整性下 `curl` 回环成功 | 成功（`pong-low`） |
| 受保护应用目录（仅 SYSTEM + 带 LOCAL 用户）读/列 | 拒绝 | 未单独跑 | 拒绝；宿主仍可读 |
| 另一个 Low 可写根 B 里的已有文件删除（当前令牌只有 A 的 SID） | 未测 | **放行**（`DEL_RC=0`；覆盖 B 被拒） | **放行**（且能覆盖） |

标签行为、失效情形和性能：

- 给可写根执行 `icacls root /setintegritylevel "(OI)(CI)L"` 后，已有子目录和文件自动继承 `Low Mandatory Level:(I)(NW)`；之后新建的也继承。重复对账如果每次重写标签会重新遍历整棵树：10,000 个文件实测首次 1.704 s、重复 1.234 s、改成 Medium 1.094 s；应在对账时先比较已有标签，已经是 Low 就跳过。现有 `EnsureRule` 加可继承能力 SID 同样会触发继承传播；同规模登记耗时同一数量级。
- 嵌套只读根：父根 Low 会让它继承 Low；在它上面显式设置 `(OI)(CI)M` 后，标签变成显式 `Medium Mandatory Level`，Low 令牌能读、不能写/建/删；把父根改成显式 Medium 后，Low 令牌在父根内也不能写/删。
- **失效情形 1（重要）**：所有 Low 可写根处于同一完整性级别；Low 令牌对挂在另一个任务/授权文件夹里的 Low 根仍有普通用户 ACL 的删除权（`low` 模式用 A 的令牌删掉 B 的文件成功，覆盖失败）。完全权限根若也被标 Low 会更糟，所以推荐方案要求完全权限根保持 Medium、不打 Low 标签。
- **失效情形 2**：用户目录里原本就显式标成 Low 的文件/目录（如某些浏览器低完整性缓存）仍可被 Low 令牌删除（实测 `outside/low.txt` 被删）；Low 令牌无法区分“这些 Low 是本次可写根打的标签”还是其他 Low。
- **失效情形 3**：先创建标签、之后从别处移动进可写根的 Medium/无标签文件不会变成 Low：实测移动进来的文件在新根内写不了（Permission denied），但删除却成功了（父目录是 Low 时被放行）；复制/新建会正常继承 Low。需要在首次对账时对已有树做继承传播，并处理迁入文件。
- **失效情形 4**：FAT/exFAT/网络共享等不支持 NTFS 完整性标签的位置，Low 令牌会被当作低于默认 Medium，写不进可写根；本方案只适用于 NTFS/支持标签的卷。
- 网络、整盘读、常用程序实测均正常；低完整性令牌仍要禁用 LOCAL 组，否则受保护应用目录会变成可读（`lowfinal` 已按禁用 LOCAL 测过）。

### b. AppContainer / 低权限应用容器

最小实验用临时 AppContainer profile（创建后删除，未碰系统设置）：

| 检查 | 默认 AppContainer（给我们的可写根无 ACE） | 给可写根加 package SID Modify、给我们自己的范围外/只读目录加 ALL APPLICATION PACKAGES RX |
| --- | --- | --- |
| 读 `C:\Windows\win.ini` | 成功（系统目录本来给 ALL APPLICATION PACKAGES RX） | 成功 |
| 读范围外用户文件、只读根用户文件 | 拒绝 | 成功（只因为我们在自己的临时目录加了 RX ACE） |
| 范围外写/删、只读根删 | 拒绝（无 ACE） | 写/删拒绝（RX 不含删除）；删除受 package SID/能力 SID 控制 |
| 可写根内新建、删除 | 拒绝（无 ACE） | 成功 |
| Python、Git 启动（打包运行时在用户 AppData） | 失败（Python 0xC0000135，Git 无法启动） | 仍失败（运行时目录没加 ACE） |
| 回环 HTTP（`curl http://127.0.0.1`） | 未跑 | **超时被拒**（AppContainer 默认隔离 loopback） |

结论：AppContainer 的访问检查确实把删除也交给 package SID/能力 SID，删除模型本身比写限制令牌完整；但“整盘可读”做不到：用户文件只授权给用户 SID，不授权给 ALL APPLICATION PACKAGES/自建 package SID。要读整盘必须给用户目录（至少用户 profile 和每个驱动器的用户数据目录）加读 ACE，这违反“不改不是我们创建的目录的 ACL”和“只保护应用自己的目录”；打包在用户 AppData 下的 Python/Node/Git 也要逐目录加 ACE。回环网络还需要管理员/`CheckNetIsolation` 之类豁免，才能跑卡片回调/本机服务。改动会把已删掉的 AppContainer 身份、profile 清理、能力 SID 逻辑重新引入（数百行），且每任务/每路径的 profile 管理比当前方案复杂，不采用。

### c. 保持现有令牌，去掉用户 SID 的写类权利

实验了三种受限令牌变体（不设 `WRITE_RESTRICTED`，限制 SID 列表包含能力 SID + 登录 SID + Everyone + Users + Authenticated Users + Interactive）：

| 模式 | 范围外用户文件读 | 只读根读 | `C:\Windows\win.ini` 读 | 范围外写/删 | 可写根内写/删 | Python/Git 启动 |
| --- | --- | --- | --- | --- | --- | --- |
| 用户 SID 仍启用（限制 SID 另含能力 SID） | 拒绝 | 拒绝 | 成功（Users 有读） | 拒绝 | 成功（写/删都受能力 SID 控制） | 失败（用户目录里的运行时读不到） |
| 用户 SID 设为仅拒绝（`SidsToDisable`） | 拒绝 | 拒绝 | 成功 | 拒绝 | **拒绝**（可写根只有用户/能力 SID，能力 SID 不在普通检查里，用户 SID 又不能授权） | 失败 |
| 把用户 SID 也放进限制 SID | 成功 | 成功 | 成功 | **写和删都放行** | 成功 | 成功，但完全没有写/删边界 |

结论：非写限制令牌的第二道检查能把删除交给能力 SID，但读整盘需要限制 SID 能在所有用户文件上获得“读”授权；用户文件只授权给用户 SID。把用户 SID 放进限制 SID 会把写/删一起放回，不放进去用户文件读不到、打包运行时也启动不了；把用户 SID 设为仅拒绝则连可写根都写不了。不可行。

### d. Windows 沙箱 / 开发驱动器 / 投影文件系统

- 本机只读探测：`WindowsSandbox.exe` 不存在，`prjflt.sys`（ProjFS 驱动）不存在；ReFS 驱动存在，但 Dev Drive 需要管理员创建 VHD/卷，属于系统设置。
- Windows Sandbox 是可选功能/Hyper-V 虚拟机，启用需管理员和重启；映射的文件夹路径与真实磁盘路径不同，不能满足“真实路径 + 同一份文件”和当前 7 万文件登记/首条命令性能要求，也带不来网络/loopback 透明行为。
- Dev Drive 只是一个 ReFS 卷，不提供按进程的删除边界。
- ProjFS 需要启用可选功能并常驻用户态提供程序，投影出来的路径不是原真实路径；要做到透明拦截现有路径仍要过滤/驱动层，不属于“不装额外东西、不要 WSL”。

### e. 其他系统机制与明确排除项

- **Low IL 单独用（不保留能力 SID）**：能挡住范围外删除，但同属 Low 的其他可写根可被任意写/删（`lowplain` 在 B 根写和删都成功），无法保留“只有本次任务写明的可写根可写”；所以 Low 只能叠在现有写限制令牌上，不能替代能力 SID。
- **按根自定义完整性级别**：Windows 完整性比较是单个令牌完整性级别与对象级别的大小关系（有序），令牌只有一个完整性标签；无法表达“可写 A 不可写 B”的集合，多个 Low 根仍互相可删。
- **条件 ACE（`Member_of`）区分能力 SID**：实测用 `Member_of {SID(能力SID)}` 构造条件 ACE 时，普通令牌、带该能力 SID 的限制 SID 令牌都拒绝（能力 SID 只在限制 SID 列表里，条件 ACE 看不到）；条件 ACE 不能用来做按根删除授权。
- **按任务用不同普通组 SID / 临时账号**：需要改本地账号/组或提权创建令牌，且可用内置组数量有限；也违反不新增身份/不改系统设置的前提。
- 明确排除：给整盘逐目录加“拒绝删除”的 ACE（要改用户未授权目录的 ACL、破坏继承和用户自己使用，且已在用户决定中排除）；文件系统过滤驱动/ProjFS 中间层（要装/启用驱动和常驻程序，复杂且不是真实路径）；拦截或扫描命令文字（用户明确禁止，容易绕过且不是权限边界）；每条命令询问用户（用户明确禁止）。

## 附录：实验命令与原始输出摘要

所有实验只在 `%TEMP%` 下新建的 `reduction-s16-exp-943e9106`（以及更早的探针目录）进行，结束后删除；未改系统/用户设置、未改未创建目录 ACL。

### 1. 现有入口复现

临时给工作树的 `HostCommandContract.java` 增加 `deleteBoundary` 用例（未提交），并临时去掉 `7c40bfee` 删参数后遗留的构造参数 `300` 以便用当前工作树源码编译检查（未提交）：

```bash
export JAVA_HOME=/home/mindtravel/tools/jdk-17.0.2
./gradlew --no-daemon :platform:windows:installDist
# 把 platform/windows/build/install/reduction/lib/*.jar 拷到 Windows 临时目录
C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe /nologo /target:exe /platform:x64 /optimize+ \
  /out:...\ReductionWorkspace.exe /r:...\System.Web.Extensions.dll /r:...\System.Core.dll ...\workspace-command.cs
C:\Users\mindtravel\tools\windows-jdk-17\jdk-17.0.21.1+2\bin\javac.exe -encoding UTF-8 \
  -cp "...\lib\*" -d ...\classes ...\HostCommandContract.java
```

```
     deleteBoundary: newOutside=DENIED overwrite=DENIED deleteFile=DELETED deleteEmptyDir=DELETED deleteTree=DELETED moveIntoWritable=MOVED renameOutside=KEPT deleteReadOnly=DELETED
PASS deleteBoundary
PASS all 23 host command cases on windows
```

### 2. 删除权归属（当前令牌，临时目录内）

```
none {'exit': 0, 'out': '', 'exists': False}
deny_file_DELETE_only {'exit': 0, 'out': '', 'exists': False}
deny_parent_DC_only {'exit': 1, 'out': "...victim.txt: Permission denied", 'exists': True}
deny_both {'exit': 1, 'out': "...victim.txt: Permission denied", 'exists': True}
```

### 3. Low IL 模式矩阵（临时目录，每种模式独立夹具）

`lowfinal` 输出摘要（`low` 结果相同且保留能力 SID 写控制）：

```
read_outside=ok read_readonly=ok read_windows=ok
write_outside_new=DENIED overwrite_outside=DENIED
delete_outside_file=DENIED delete_outside_emptydir=DENIED delete_outside_tree=DENIED
rename_outside=DENIED move_outside_to_writable=DENIED delete_readonly_file=DENIED
write_inside_new=ok modify_inside_existing=ok delete_inside=ok read_inside=ok nested_inside=ok
git_commit=ok(initial) python_version=ok(py-ok) node_version=ok(node-ok) git_version=ok(2.56.1.windows.2)
```

标签边界与嵌套只读：

```
after A low: A=Low:(OI)(CI)(NW), B=Low:(I)(OI)(CI)(NW), b=Low:(I)(NW), a=Low:(I)(NW)
after B medium: B=Medium:(OI)(CI)(NW), b=Medium:(I)(NW)
nested read=ok; nested write=DENIED; nested delete=DENIED; nested create=DENIED
outside low delete=R=0(deleted); outside medium delete=DENIED
moved_medium label=[]; modify=DENIED; delete=R=0(deleted)
after A medium: A=Medium:(OI)(CI)(NW), sib=Medium:(I)(OI)(CI)(NW), s=Medium:(I)(NW)
write A after medium=DENIED; delete A a.txt after medium=DENIED
```

跨 Low 根（`low` 令牌只有 A 的能力 SID，删除 B 的 Low 文件）：

```
low exit 0 out "DEL_RC=0\n... B/keep.txt: Permission denied\nWRITE_RC=1" B_del_exists False B_keep x
```

性能（10,000 个文件，`icacls /setintegritylevel`）：

```
create 13.45 s
low1 exit 0 time 1.704 s
low2 exit 0 time 1.234 s
medium1 exit 0 time 1.094 s
```

低完整性 + 禁用 LOCAL 的受保护目录和网络：

```
private read=Permission denied; private ls=Permission denied; visible read=ok
loopback exit 0 out pong-low
host private read=private-secret
```

### 4. 候选 c（非写限制令牌变体，`cmd.exe` 直接内置命令）

```
candfull: read_outside DENIED, read_readonly DENIED, read_windows ok,
          write_outside DENIED, delete_outside DENIED, write_inside ok, delete_inside ok,
          python exit=3221225781, git exit=1 error launching git
denyonly: read_outside DENIED, read_readonly DENIED, read_windows ok,
          write_outside/delete_outside/write_inside/delete_inside ALL DENIED,
          python/git 启动失败
canduser: read_outside ok, read_readonly ok, read_windows ok,
          write_outside ok, delete_outside ok, write_inside ok, delete_inside ok,
          python/git ok（无删除边界）
```

### 5. 候选 b AppContainer（临时 profile，创建后删除）

```
default: read_outside DENIED, read_windows ok, write_inside DENIED, write_outside DENIED,
         delete_inside DENIED, delete_outside DENIED, python exit=3221225781, git error launching
granted: read_outside ok, read_readonly ok, write_outside DENIED,
         delete_outside DENIED (victim kept), delete_readonly DENIED (kept),
         write_inside ok, delete_inside ok (unless cmd.exe 内部 del，需用 busybox rm 验证),
         python/git still fail, network_loopback curl exit=28 timeout
```

（AppContainer 用 `cmd.exe /c del` 在可写根内删除时受 cmd 自身限制返回拒绝，换复制进临时目录的 busybox `rm` 后删除成功；范围外/只读根删除始终拒绝。）

### 6. 条件 ACE 实验

```
SDDL: D:P(A;;FA;;;SY)(A;;FA;;;BA)(XA;;FA;;;<user>;(Member_of {SID(S-1-5-21-...-4444)}))
user/current(cap)/low(cap)/lowplain: cat secret -> Permission denied
```

### 7. 删除权归属、`.git` 保护（`lowplain`，临时目录）

```
init/commit: exit 0 ... 7f538c3 first
deny .git Delete + parent DeleteSubdirectoriesAndFiles via .NET:
commit exit 0 ... ddb7b87 second; rm -rf .git exit 1 (Permission denied)
```
