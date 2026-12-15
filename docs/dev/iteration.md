# 迭代内环

日常改代码时，不用等完整的发版流程。先跑第一层：只编译、测试这次改动过的 Gradle 模块以及依赖它们的模块，再从源码启动桌面。目标是几分钟内看到结果。

```bash
bash dev/build/iterate.sh
bash dev/build/run-desktop.sh
```

`iterate.sh` 默认和 `HEAD` 比较，把未暂存、已暂存和未跟踪的文件都算进来。它从 Gradle 自己注册的项目图里找每个文件最近的模块，再从 Gradle 的依赖边找依赖方，最后用一次 Gradle 调用跑这些模块的 `test`。加上 `--compile-only` 只编译，不跑测试；`--base REF` 可以换比较基线，例如 `--base origin/main`。

```bash
bash dev/build/iterate.sh --base origin/main
bash dev/build/iterate.sh --compile-only
```

改动不在任何 Gradle 模块里时，脚本不硬塞一个 Gradle 任务：`dev/release/**` 会跑 Python 发布测试，`dev/checks/platform/windows/*.ps1` 会打印受影响的 Windows fixture 脚本，文档等其它文件直接说明没有 Gradle 工作。运行前会打印选中的任务，结束后打印实际耗时。

`run-desktop.sh` 从源码启动桌面宿主，使用临时资料、配置和工具目录以及一个空闲端口，不会读写真实个人资料，也不会占用 8781。它打印访问地址，按 Ctrl-C 停止并清理临时目录。在 WSL 上启动的是后端宿主（没有 Windows 外壳），用浏览器打开打印的地址即可。

## 三层验证分别证明什么

```mermaid
flowchart TB
  Change["改代码"] ==> Iterate["第一层 · 迭代内环<br/>iterate.sh + run-desktop.sh"]
  Iterate ==>|模块和依赖方测试通过<br/>桌面能从源码启动| Internal["第二层 · 内部候选<br/>release.sh internal / check<br/>冻结源码跑完整 :verifyRelease"]
  Internal ==>|完整门禁通过| Beta["第三层 · Beta<br/>release.sh ship beta X.Y.Z<br/>渠道包、签名、本机安装、公网回读"]

  Iterate -.->|dev/release 改动| Python["Python 发布测试"]
  Iterate -.->|Windows .ps1 改动| Fixture["打印要跑的 Windows fixture"]
```

| 层级 | 命令 | 证明 | 不证明 |
| --- | --- | --- | --- |
| 第一层：迭代内环 | `dev/build/iterate.sh`、`dev/build/run-desktop.sh` | 改动模块及其依赖方能编译、通过各自测试；桌面能在这个隔离资料上从源码启动 | 完整 `:verifyRelease`、Android APK、Windows 安装包验收、真实前端旅程、签名和公网发布 |
| 第二层：内部候选 | `bash dev/release/release.sh internal` 或 `check` | 冻结的源码整体通过 `:verifyRelease`，并生成可复用的内部候选 | 目标渠道的包、签名、本机安装和公网文件 |
| 第三层：Beta | `bash dev/release/release.sh ship beta X.Y.Z` | 渠道包通过准备检查、签名和 Windows 包验收，当前提交的真实用例回执挡发版三类三次全过，本机安装的确实是这一版，公网文件完整回读 | 所有真实设备和全部功能的现场验收；缺凭据的真实用例记 `not-run`，不阻塞确定性门禁，但正式封存不通过 |

第一层用来快速发现“改坏了谁”，不是发版门禁的替代品。第二层才把通过的结论绑定到冻结源码；第三层才产生用户能安装和下载的渠道产物。真实联网模型验收按[标准测试与发版流程](release-workflow.md)记录，不放进确定性门禁；正式封存要求同一提交的三遍回执通过。

非 Gradle 改动由各自的检查负责：发布工具改动跑 `dev/release` 的 Python 测试；Windows fixture 改动按打印出的检查编号和脚本在 Windows 环境运行。两类结果都不会被算成完整发版验收。
