# Windows 原生 JUnit 验收

在 Git 工作树中准备候选，并将 Gradle 日志保存到构建输出目录。生产 JAR 来自实际的 Windows `installDist/lib`，测试 JAR、test fixtures、JUnit 和 Hamcrest 均由 Gradle 的依赖解析提供。

```sh
mkdir -p build/reports
./gradlew --offline --console=plain :dev:checks:integration:desktop-windows:prepareWindowsNativeTests > build/reports/windows-native-build.log 2>&1
```

将 `dev/checks/integration/desktop-windows/build/windows-native-tests` 完整复制到 Windows 可读目录。`latest.json` 指向以 SHA-256 命名的不可变清单；要重复运行同一候选，可直接指定其中的 `manifest.json`。清单记录 Git commit、dirty 状态、生产和测试来源摘要、有序类路径及每个 JAR 的哈希。

在 Windows 使用 Python 3.9 或更新版本执行。示例变量分别提供候选目录、证据目录、对应源码工作树、Java 17 或更新版本、Git、原生工作区 Python 和已解压的 Windows 发布包。发布包目录包含 `release-manifest.json`、`lib` 和 `shell`。

```powershell
& $Python dev/checks/integration/desktop-windows/native_windows.py run `
  --manifest (Join-Path $Candidate latest.json) --results $Evidence --checkout $Checkout `
  --java $Java --git $Git --workspace-python $WorkspacePython --package $ReleaseBundle
```

若只验证 Gradle 分发产物，可用 `--supervisor <workspace_command.py>` 代替 `--package`。运行器会核对两个 Python helper 的源码摘要，并记录原生助手和外部工具的实际哈希。提供发布包时，还会比对版本、发布清单和整个生产库目录。

复测原 45 项时，在准备命令加 `-PnativeTestScope=baseline`，在运行命令加 `--lane baseline`。日志核对全部 45 个原用例的身份、失败数和跳过数，也检查缺类与重叠文件锁异常。运行回执记录分发目录、测试类目录和清单摘要。

每次运行使用独立的配置、数据、用户主目录、临时目录和证据目录。`cases.json` 给出每个用例的结果，`windows-native.log` 保留原始输出，`run.json` 记录候选和工具身份。验收要求 Gradle 测试产物中发现的所有 Windows/JVM 用例均实际执行并通过，跳过、假设未满足、测试失败或日志出现 `OverlappingFileLockException` 均导致失败。

只检查候选完整性可执行 `python native_windows.py verify <manifest.json>`。在本目录执行 `python -B -m unittest test_native_windows` 可运行隔离的类路径负控。

## 从发布冻结点交接到 Windows

在 internal 阶段的同一个已解包源码目录、同一个 Gradle 调用中，同时请求 Windows 分发和 `prepareWindowsNativeTests`。把 `-PnativeTestCheckpoint=<本次检查点目录>` 指向包含 `stage.json`、`inputs.json` 和 `source.tar` 的检查点。生产器重算归档 SHA、源文件哈希/模式清单和 candidate ID，再将解包文件与该候选逐件核对。若检查点提供 `sourceGit`，清单携带其 commit/dirty；旧检查点只记录其确实封存的候选与归档身份。

完成该次 Gradle 调用后，在清理构建目录前归档测试材料。使用本次构建的真实日志路径。

```sh
python3 dev/checks/integration/desktop-windows/native_windows.py retain \
  --manifest "$SNAPSHOT/dev/checks/integration/desktop-windows/build/windows-native-tests/latest.json" \
  --output "$RUN_DIR/windows-native-tests.zip" --build-log "$GRADLE_LOG"
```

在 Windows 解压测试材料，传入归档内的 `latest.json` 和同一阶段实际构建的发布 ZIP。`--package` 支持直接读取 ZIP，会核对真实生产 JAR 字节；未单独指定 `--supervisor` 时，仅取出发布清单校验过的四个工作区原生助手。`--temp-root` 可以指定短的本地临时根，以便 SQLite 和嵌套工作区在 Windows 的路径长度限制内运行。每轮在根下另建独立临时目录，证据仍写入 `--results`。

归档同时保存构建日志和 SHA-256、测试清单 SHA、来源身份以及全部可移植 classpath。把 `run.json`、`cases.json`、原生日志与该归档一同留存，即可对照 releaseId、sourceVersion、发布 ZIP 和原生测试清单。

## 用例发现和图片验收

准备任务读取测试 JAR 中每个方法的 JUnit 注解，自动发现 Windows 平台、桌面宿主、桌面 Windows/SuperAgent 集成、SuperAgent 应用适配及有测试源码的 desktop-common。九个历史类仅提供原 45 项的最低回归基线。新增可执行用例必须出现在封存清单及验收结果中，不能手工挑选测试类。

默认的 `--lane all` 在两个独立 JVM 中分别运行离线用例和图片回传用例。只有两个 JVM 都完成实际用例且逐类方法与清单吻合，`run.json` 中的 `completeSuite` 才为真。排查时可单独使用 `--lane offline` 或 `--lane picture`；它们各自生成局部回执。

图片来自受控测试目录中真实生成的四色 PNG。构建使用本次分发 JAR 中的 `harness/run-agent.sh status` 读取已完成的测试记录，并核对它输出的图片和文件摘要。清单固定这份状态、PNG 和打包脚本的 SHA-256。图片 JVM 才会获准读取 `--auth-file <OpenCode auth.json>` 或 `REDUCTION_TEST_DEEPSEEK_AUTH_FILE`；离线 JVM 清除这两个 DeepSeek 凭据来源。模型请求使用既有图片验收测试规定的官方 `deepseek-flash`。没有授权凭据时，图片步骤标为阻塞，完整验收失败。
