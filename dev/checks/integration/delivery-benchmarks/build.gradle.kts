import java.io.File
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.LibraryElements
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins { kotlin("jvm") }

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.setSrcDirs(listOf("runner")) }
    sourceSets.test { kotlin.setSrcDirs(listOf("test")) }
}
sourceSets.main { resources.setSrcDirs(emptyList<String>()) }
sourceSets.test { resources.setSrcDirs(emptyList<String>()) }

val desktopOs = providers.systemProperty("os.name").get()
val platformProject = when {
    desktopOs.startsWith("Windows", ignoreCase = true) -> ":platform:windows"
    desktopOs.equals("Linux", ignoreCase = true) -> ":platform:wsl"
    else -> null
}

// The real desktop entry lives in the host application; the runner drives it through the same objects.
val friendOwners = setOf(":app:desktop-superagent-host", ":plugin:standard:chat")
configurations.compileClasspath {
    attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
}
val friendJars = configurations.compileClasspath.get().incoming.artifactView {
    componentFilter { it is ProjectComponentIdentifier && it.projectPath in friendOwners }
}.files
tasks.named<KotlinCompile>("compileKotlin") {
    dependsOn(friendJars)
    compilerOptions.freeCompilerArgs.add(provider {
        "-Xfriend-paths=" + friendJars.files.sortedBy { it.path }.joinToString(",") { it.absolutePath }
    })
}

dependencies {
    implementation(project(":runtime:platform"))
    implementation(project(":logging:runtime-adapter"))
    implementation(project(":logging:diagnostics"))
    implementation(project(":logging:audit"))
    implementation(project(":runtime:api"))
    implementation(testFixtures(project(":runtime:api")))
    implementation(project(":runtime:chat"))
    implementation(project(":runtime:config"))
    implementation(testFixtures(project(":runtime:config")))
    implementation(testFixtures(project(":runtime:loading")))
    implementation(testFixtures(project(":app:desktop-common")))
    implementation(project(":runtime:http"))
    implementation(project(":runtime:lifecycle"))
    implementation(project(":runtime:loading"))
    implementation(project(":runtime:model"))
    implementation(project(":runtime:permissions"))
    implementation(project(":runtime:tool"))
    implementation(project(":runtime:workspace"))
    implementation(project(":data"))
    implementation(project(":plugin:harness:shared"))
    implementation(project(":plugin:harness:superagent:core"))
    implementation(project(":plugin:harness:superagent:runtime"))
    implementation(project(":plugin:model:support"))
    implementation(project(":plugin:model:deepseek"))
    implementation(project(":plugin:standard:cards"))
    implementation(project(":plugin:standard:cards:format"))
    implementation(project(":plugin:standard:cards:tools"))
    implementation(project(":plugin:standard:chat"))
    implementation(project(":plugin:standard:settings"))
    implementation(project(":plugin:skill"))
    implementation(project(":plugin:tool:workspace"))
    implementation(project(":plugin:tool:search"))
    implementation(project(":plugin:tool:support"))
    implementation(project(":app:desktop-superagent-host"))
    implementation(files(rootProject.file("dev/build/vendor/markdown/jsoup-1.18.3.jar")))
    implementation("org.json:json:20240303")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    runtimeOnly("org.xerial:sqlite-jdbc:3.46.1.3")
    platformProject?.let { runtimeOnly(project(it)) }
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    // The parser test reads the same cases file the runner does.
    systemProperty("deliveryBenchmarkCasesFile", rootProject.file("dev/checks/integration/delivery-benchmarks/cases/cases.json").absolutePath)
}

// Every benchmark run keeps its own profile; the same variables the desktop launcher passes to the host.
val benchmarkProfile = layout.buildDirectory.dir("benchmark-profile")
val deliveryBenchmarkRuntimeClasspath = sourceSets.main.get().runtimeClasspath
val deliveryBenchmarkDependencyClasspath = configurations.runtimeClasspath.get()

// Source: docs/overview/plugin-architecture.md "最小组装" — the delivery benchmark runs on the
// minimal plugin set, and any module outside this allowlist fails the classpath gate.
// Source: docs/overview/plugin-architecture.md "最小组装". Only plugin modules are gated: the app
// assembly layer and platform/端 are wiring, and support libraries ship with the plugins that use them.
val allowedDeliveryBenchmarkPlugins = setOf(
    "harness:superagent:core",
    "harness:superagent:runtime",
    "model:deepseek",
    "tool:search",
    "tool:workspace",
    "skill",
    "standard:chat",
    "standard:cards",
    "standard:settings",
)
// A plugin's own submodules and shared support libraries are not separate plugins.
val allowedDeliveryBenchmarkPluginPrefixes = listOf("standard:cards:", "harness:shared", "model:support", "tool:support")

val verifyDeliveryBenchmarkClasspath by tasks.registering {
    group = "verification"
    description = "Fail when the delivery benchmark runtime classpath contains plugins outside the minimal set."
    dependsOn(tasks.named("classes"))
    inputs.files(deliveryBenchmarkDependencyClasspath)

    doLast {
        val modules = deliveryBenchmarkDependencyClasspath.incoming.artifactView {
            // Third-party jars have no ProjectComponentIdentifier and are allowed through.
            componentFilter { it is ProjectComponentIdentifier }
        }.artifacts.artifacts.map { artifact ->
            (artifact.id.componentIdentifier as ProjectComponentIdentifier).projectPath.removePrefix(":")
        }.toSortedSet()

        val plugins = modules.filter { it.startsWith("plugin:") }.map { it.removePrefix("plugin:") }
        val disallowed = plugins.filterNot { module ->
            module in allowedDeliveryBenchmarkPlugins || allowedDeliveryBenchmarkPluginPrefixes.any { module.startsWith(it) }
        }

        if (disallowed.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine("Delivery benchmark classpath contains plugins outside the minimal set:")
                    disallowed.forEach { appendLine("  - $it") }
                    append("Allowed plugins: ")
                    append(allowedDeliveryBenchmarkPlugins.sorted().joinToString(", "))
                    appendLine("; support/submodule prefixes: ")
                    append(allowedDeliveryBenchmarkPluginPrefixes.joinToString(", "))
                },
            )
        }

        logger.lifecycle("Delivery benchmark classpath matches the minimal plugin set (${plugins.size} plugins).")
    }
}

val exportRunPdfs by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Render a finished run's cards to PDF and publish one zip per case: -Prun=<run directory>."
    dependsOn(tasks.named("classes"))
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.checks.deliverybenchmarks.ExportRunKt")
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(providers.gradleProperty("run").getOrElse(rootProject.layout.projectDirectory.dir("dev/local/delivery-benchmarks/runs").toString()))
    })
}

val runDeliveryBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Drive the desktop SuperAgent with deepseek-flash and write a delivery verdict under dev/local/delivery-benchmarks/runs."
    dependsOn(tasks.named("classes"))
    // The benchmark runs on the minimal plugin set; the gate fails before anything is sent.
    dependsOn(verifyDeliveryBenchmarkClasspath)
    classpath = deliveryBenchmarkRuntimeClasspath
    mainClass.set("com.mindtravel.reduction.checks.deliverybenchmarks.DeliveryBenchmarkKt")
    environment("REDUCTION_CONFIG_DIR", benchmarkProfile.get().dir("config").asFile.absolutePath)
    environment("REDUCTION_DATA_DIR", benchmarkProfile.get().dir("data").asFile.absolutePath)
    environment("REDUCTION_TOOLS_DIR", benchmarkProfile.get().dir("tools").asFile.absolutePath)
    systemProperty("deliveryBenchmarkCases", providers.gradleProperty("cases").getOrElse("01-orca-research"))
    // Blank follows the shipped desktop default; -Pharness=superagent or superagent-beta selects one.
    systemProperty("deliveryBenchmarkHarness", providers.gradleProperty("harness").getOrElse(""))
    systemProperty("deliveryBenchmarkTimeoutMinutes", providers.gradleProperty("timeoutMinutes").getOrElse("40"))
    // One turn may not wait for its reply longer than this before the case fails with the state it saw.
    systemProperty("deliveryBenchmarkTurnTimeoutSeconds", providers.gradleProperty("turnTimeoutSeconds").getOrElse("300"))
    systemProperty("deliveryBenchmarkRunsRoot", rootProject.file("dev/local/delivery-benchmarks/runs").absolutePath)
    systemProperty("deliveryBenchmarkCasesFile", rootProject.file("dev/checks/integration/delivery-benchmarks/cases/cases.json").absolutePath)
    systemProperty("deliveryBenchmarkProjectRoot", rootProject.projectDir.absolutePath)
    systemProperty("deliveryBenchmarkKeepProfile", providers.gradleProperty("keepProfile").getOrElse(""))
    systemProperty("file.encoding", "UTF-8")
    jvmArgs("-Dfile.encoding=UTF-8")
    // The credential is read inside this process from the file the operator names; it is never echoed.
    val authFile = providers.environmentVariable("REDUCTION_TEST_DEEPSEEK_AUTH_FILE")
    if (authFile.isPresent) environment("REDUCTION_TEST_DEEPSEEK_AUTH_FILE", authFile.get())
}

val summarizeLiveCases by tasks.registering {
    group = "verification"
    description = "One markdown table for the latest delivery benchmark run and the live correction receipts."
    mustRunAfter(runDeliveryBenchmark, ":app:desktop-superagent-host:test")
    doLast {
        val runsRoot = rootProject.file("dev/local/delivery-benchmarks/runs")
        val summary = File(runsRoot, "summary.md")
        val rows = if (summary.isFile) summary.readLines().filter { it.startsWith("| ") && !it.startsWith("| 时间") && !it.startsWith("| :--") }
            .map { line -> line.trim().trim('|').split("|").map(String::trim) } else emptyList()
        val latest = rows.lastOrNull()?.firstOrNull()
        val benchmark = if (latest == null) emptyList() else rows.filter { it.firstOrNull() == latest }
        val receipts = rootProject.file("app/desktop-superagent-host/build/model-judged-correction-live")
            .listFiles { file -> file.isFile && file.name.endsWith(".json") }
            ?.sortedBy { it.name }?.map { file ->
                val text = file.readText()
                fun field(name: String) = Regex("\"" + name + "\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.getOrNull(1).orEmpty()
                Triple(field("case").ifBlank { file.nameWithoutExtension }, field("liveAcceptance"), field("error"))
            }.orEmpty()
        val out = buildString {
            appendLine("# 真实用例最近结果")
            appendLine()
            if (latest != null) appendLine("基准运行：`$latest`")
            appendLine()
            appendLine("| 用例 | 来源 | 结果 | 说明 |")
            appendLine("| :-- | :-- | :-- | :-- |")
            for (row in benchmark) {
                val id = row.getOrNull(2).orEmpty()
                val passed = row.getOrNull(3).orEmpty()
                val wall = row.getOrNull(4).orEmpty()
                val ticket = row.getOrNull(5).orEmpty()
                val note = row.getOrNull(7).orEmpty()
                appendLine("| $id | 交付基准 | $passed | 耗时 $wall；工单 $ticket；$note |")
            }
            for ((id, acceptance, error) in receipts) {
                val result = when (acceptance) {
                    "passed" -> "通过"
                    "failed" -> "失败"
                    "not-run" -> "未运行"
                    else -> acceptance
                }
                appendLine("| $id | 改口与撤回 | $result | ${error.replace("\n", " ").take(200)} |")
            }
        }
        val target = File(runsRoot, "live-cases-summary.md")
        target.parentFile.mkdirs()
        target.writeText(out)
        logger.lifecycle("live cases summary: ${target.absolutePath}")
        logger.lifecycle(out)
    }
}
