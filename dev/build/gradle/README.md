# Gradle 构建工具

这里是由根 `settings.gradle.kts` 的 `pluginManagement.includeBuild` 显式加载的独立构建。
`com.mindtravel.reduction.buildlogic` 插件把 `GenerateWebAssets`、`StageWebAssets` 和
`GenerateLauncherIcons` 提供给根项目及 Android 构建脚本，任务类源码放在 `src/`。

Wrapper 的 JAR 和分发配置放在 `wrapper/`，标准入口 `gradlew` 与 `gradlew.bat` 留在仓库根目录。
插件配置根 `Wrapper` 任务的 `jarFile` 和 `scriptFile`；执行 `./gradlew wrapper --gradle-version <版本>`
重新生成或升级时，新脚本仍指向这里的 JAR，配置文件也写在 JAR 旁边。
不要通过编辑生成脚本来维护下一次升级所需的路径。

迁移验收应在隔离源码副本执行 Wrapper 重新生成，核对两个根入口、此处的 JAR/配置和生成脚本中的
类路径，再运行项目门禁。构建缓存位于 Gradle 的常规输出目录，不属于构建逻辑源码。
