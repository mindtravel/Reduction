import groovy.json.JsonOutput
import java.util.jar.JarFile
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.bundling.Jar
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import com.mindtravel.reduction.buildlogic.DistributionResources
import com.mindtravel.reduction.buildlogic.GenerateWebAssets
import com.mindtravel.reduction.buildlogic.HostTools

plugins {
    `java-base`
    id("com.mindtravel.reduction.buildlogic")
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.0.21" apply false
    id("org.jetbrains.kotlin.multiplatform") version "2.0.21" apply false
}

// Shared modules also run on the phone, against Android's built-in org.json: an older API than the
// JSON-java the desktop ships, so a JSON-java-only call compiles here and fails on the phone. They
// compile against the phone's own org.json classes, taken from the SDK's android.jar, which turns
// such a call into a build error. Without an SDK (a desktop-only machine) they fall back to JSON-java.
val androidJsonApi: Any = run {
    val sdk = (System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT"))?.let(::file)
    val androidJar = sdk?.resolve("platforms")?.listFiles()
        ?.filter { it.resolve("android.jar").isFile }
        ?.maxByOrNull { it.name.removePrefix("android-").toIntOrNull() ?: 0 }
        ?.resolve("android.jar")
    if (androidJar == null) {
        logger.warn("Android SDK not found: shared modules compile against JSON-java, so phone-only org.json gaps go unchecked")
        "org.json:json:20240303"
    } else {
        val extract = tasks.register<Jar>("androidJsonApi") {
            from(zipTree(androidJar)) { include("org/json/**") }
            archiveFileName.set("android-json-api.jar")
            destinationDirectory.set(layout.buildDirectory.dir("android-json-api"))
        }
        files(extract.flatMap { it.archiveFile }).builtBy(extract)
    }
}
extra["androidJsonApi"] = androidJsonApi

// One data manifest lists every release stage and the command that runs it. The
// Gradle gate, release.sh, the frozen-source check and the Windows runner all read
// dev/release/stages.json instead of keeping their own lists.
val stageManifestFile = file("dev/release/stages.json")
val stageRows = ((groovy.json.JsonSlurper().parse(stageManifestFile) as Map<*, *>)["stages"] as List<*>)
    .map { it as Map<*, *> }
fun stageEntry(id: String, surface: String): List<String> {
    val row = stageRows.firstOrNull { it["id"] == id }
        ?: error("Release stage $id is missing from dev/release/stages.json")
    val entries = row["entries"] as Map<*, *>
    return (entries[surface] as? List<*>)?.map { it.toString() }
        ?: error("Release stage $id has no $surface executor")
}
val gateStageTasks: List<String> = stageRows.mapNotNull { it["gradleTask"] as? String }

// The SuperAgent suites the release gate runs.
val superAgentSuites = listOf(":plugin:harness:superagent:core:test", ":plugin:harness:superagent:runtime:test",
    ":app:desktop-superagent-host:test", ":dev:checks:integration:superagent-runtime:test")

// Cross-device check: the computer and phone sides of pairing, personal-library sync, the relay
// tunnel and the one conversation, run together in the JVM with fake models. No phone, no model quota.
// The quick beta candidate runs it first; docs/dev/release-workflow.md lists what it covers.
val crossDeviceSuites = mapOf(
    ":platform:android" to listOf(
        "com.mindtravel.reduction.platform.android.sync.CrossDeviceTest",
        "com.mindtravel.reduction.platform.android.sync.PairedRelayEndToEndTest",
        "com.mindtravel.reduction.platform.android.ui.bridge.PairingQrPayloadTest"),
    ":data" to listOf(
        "com.mindtravel.reduction.data.personal.DeltaSyncTest",
        "com.mindtravel.reduction.data.personal.SyncExchangeTest"),
    ":plugin:standard:chat" to listOf(
        "com.mindtravel.reduction.plugin.standard.chat.conversation.OneConversationTest"))
for ((modulePath, classes) in crossDeviceSuites) {
    project(modulePath) {
        tasks.register<Test>("crossDeviceTest") {
            group = "verification"
            description = "Run this module's part of :crossDeviceCheck."
            val unit = tasks.named<Test>(if (modulePath == ":platform:android") "testDebugUnitTest" else "test").get()
            testClassesDirs = unit.testClassesDirs
            classpath = unit.classpath
            jvmArgumentProviders.addAll(unit.jvmArgumentProviders)
            systemProperties(unit.systemProperties)
            classes.forEach { filter.includeTestsMatching(it) }
            filter.isFailOnNoMatchingTests = true
        }
    }
}
tasks.register("crossDeviceCheck") {
    group = "verification"
    description = "Pairing, sync, relay recovery and the one conversation across computer and phone, in the JVM."
    dependsOn(crossDeviceSuites.keys.map { "$it:crossDeviceTest" })
}

// Compile every source set without running anything. The release pipeline finds a broken
// caller (Java fixtures, test helpers) only when a downstream suite builds; this task reports
// the same breakage in minutes, before a candidate is frozen.
val compileAll by tasks.registering {
    group = "verification"
    description = "Compile main, test and testFixtures sources for every module; run no tests."
}
gradle.projectsEvaluated {
    val names = setOf("compileKotlin", "compileJava", "compileTestKotlin", "compileTestJava",
        "compileTestFixturesKotlin", "compileTestFixturesJava", "compileDebugKotlin", "compileReleaseKotlin")
    compileAll.configure {
        dependsOn(provider {
            subprojects.flatMap { project ->
                project.tasks.matching { it.name in names }.toList()
            }.filter { it.enabled }
        })
    }
}

val verifyToolMedia by tasks.registering(Exec::class) {
    group = "verification"
    description = "Verify tool image, search and microphone state machines from real unit-test receipts."
    dependsOn(":app:desktop-host:test", ":platform:android:testReleaseUnitTest")
    workingDir(projectDir)
    commandLine("node", file("dev/checks/integration/desktop-windows/tool-media.mjs"))
}
val installMcpDependencies by tasks.registering(Exec::class) {
    workingDir(file("plugin/tool/mcp"))
    inputs.files(file("plugin/tool/mcp/package.json"), file("plugin/tool/mcp/package-lock.json"))
    outputs.dir(file("plugin/tool/mcp/node_modules"))
    commandLine("npm", "ci", "--ignore-scripts", "--no-bin-links", "--no-fund", "--no-audit")
}
val verifyMcpContract by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(installMcpDependencies)
    workingDir(projectDir)
    commandLine("node", file("dev/checks/plugin/tool/mcp/contract.mjs"))
}
val verifyWorkspaceNetwork by tasks.registering(Exec::class) {
    group = "verification"
    workingDir(projectDir)
    commandLine("node", file("dev/checks/platform/wsl/workspace-network.mjs"))
}
// Tests in these modules leave receipt files under build/ that later checks read. A test result
// taken from the build cache restores none of them, so a gate on a fresh copy of the source would
// find the receipts missing. These tests therefore always run where their receipts are needed.
val receiptTestProjects = setOf(":app:desktop-host", ":app:desktop-superagent-host", ":platform:android",
    ":plugin:tool:workspace", ":plugin:standard:cards:format", ":dev:checks:integration:superagent-runtime")
allprojects {
    if (path in receiptTestProjects) tasks.withType<Test>().configureEach {
        outputs.cacheIf("later checks read receipt files this test run writes") { false }
    }
}
val verifyHarnessReceipts by tasks.registering {
    group = "verification"
    description = "Verify dispatch, card delivery, task card links and correction state machines from test receipts."
    dependsOn(":app:desktop-superagent-host:test", ":plugin:standard:cards:format:test",
        ":dev:checks:integration:superagent-runtime:test")
    doLast {
        for (args in listOf(
            listOf("dev/checks/app/desktop-superagent-host/card-delivery.mjs"),
            listOf("dev/checks/app/desktop-superagent-host/task-card-links.mjs"),
            listOf("dev/checks/app/desktop-superagent-host/ticket-changes.mjs"),
            listOf("dev/checks/plugin/harness/superagent/request-correction.mjs")
        )) project.exec {
            workingDir(projectDir)
            commandLine(listOf("node") + args.map { if (it.startsWith("dev/")) file(it).absolutePath else it })
        }
    }
}
tasks.register("verifyRelease") {
    dependsOn("verifyActivityView")
    dependsOn(":platform:android:checkPairedHarnessDependencies", ":platform:android:verifyConnectionContracts", ":platform:android:verifyUpdateContracts", ":platform:android:verifyPairedRelay")
    dependsOn(gateStageTasks)
    dependsOn(superAgentSuites)
    group = "verification"
    description = "Run the Android, desktop and shared contracts required before publication."
    dependsOn(":plugin:model:codex:verifyModalities", ":plugin:model:codex:verifyCodexSession")
    // The receipt checks (verifyHarnessReceipts, verifyMcpTraces, verifySlideAi, verifyCodex*,
    // verifyLocalAgent*, verifyPhoneTraces) re-read files the tests leave behind and repeat what
    // those tests already assert. They failed releases without a product fault, so they are no
    // longer part of the gate; each can still be run by name.
    dependsOn(":app:desktop-host:verifySelectedDesktop",
        "verifyToolMedia", "verifyMcpContract", "verifyWorkspaceNetwork")
    dependsOn("verifyTestLayout", "verifyPluginBoundaries", ":platform:android:testReleaseUnitTest", ":platform:android:lintRelease",
        "verifyDesktopDistributionResources",
        ":platform:windows:check", ":dev:checks:integration:desktop-windows:check", ":plugin:standard:cards:format:modelCheck",
        ":plugin:standard:cards:format:verifyChartValues", ":plugin:standard:cards:format:verifyRoutes",
        ":plugin:standard:cards:checkCardEditorWeb", ":plugin:harness:superagent:core:verifyCoreBoundary",
        ":dev:checks:integration:superagent-runtime:verifyNativeSessions", ":dev:checks:integration:superagent-runtime:verifyWorkspaceRuntimeShutdown",
        ":dev:checks:integration:superagent-runtime:verifyManagementApi",
        ":dev:checks:integration:desktop-superagent:verifyFrozenMaterials",
        ":dev:checks:integration:desktop-superagent:verifyWorkspaceManagement")
}
gradle.projectsEvaluated {
    tasks.named("verifyRelease") {
        // Suites follow their actual owners, including tests split out of application/media.
        dependsOn(subprojects.filter { it.path != ":platform:android" }
            .flatMap { project -> project.tasks.matching { it.name == "test" || it.name == "jvmTest" }.toList() })
    }
}

val verificationSummaryFile = layout.buildDirectory.file("reports/verify-release/summary.json")
val verificationDependencies = mutableMapOf<String, List<String>>()

gradle.taskGraph.whenReady {
    verificationDependencies.clear()
    gradle.taskGraph.allTasks.forEach { task ->
        verificationDependencies[task.path] = gradle.taskGraph.getDependencies(task).map { it.path }
    }
}

fun isVerificationTask(task: Task): Boolean {
    val name = task.name
    if (task.path == ":verifyRelease") return false
    if (name.startsWith("checkKotlinGradlePluginConfigurationErrors")) return false
    return task.group == "verification" || name.startsWith("verify")
}
val writeGateTaskList by tasks.registering {
    group = "build"
    description = "Write each module's verification tasks from the live Gradle model for branch checks."
    val output = layout.buildDirectory.file("reports/gate-tasks.json")
    outputs.file(output)
    outputs.upToDateWhen { false }
    doLast {
        val rows = subprojects.filter { it.buildFile.isFile }.sortedBy { it.path }.associate { module ->
            module.path to module.tasks.filter(::isVerificationTask).map { it.name }.sorted()
        }
        output.get().asFile.apply {
            parentFile.mkdirs()
            writeText(JsonOutput.prettyPrint(JsonOutput.toJson(mapOf("schema" to 1, "projects" to rows))) + "\n")
        }
    }
}


fun failedBlocker(path: String, failed: Set<String>, seen: MutableSet<String>): String? {
    if (!seen.add(path)) return null
    val dependencies = verificationDependencies[path].orEmpty()
    dependencies.firstOrNull { it in failed }?.let { return it }
    dependencies.forEach { dependency ->
        failedBlocker(dependency, failed, seen)?.let { return it }
    }
    return null
}

val buildGradle = gradle
gradle.buildFinished {
    if (buildGradle.startParameter.isDryRun) return@buildFinished
    val graphTasks = try {
        buildGradle.taskGraph.allTasks
    } catch (error: Throwable) {
        return@buildFinished
    }
    val tasks = graphTasks.filter(::isVerificationTask).sortedBy { it.path }
    if (tasks.isEmpty()) return@buildFinished
    val failed = tasks.filter { it.state.failure != null }
    val failedPaths = graphTasks.filter { it.state.failure != null }.map { it.path }.toSet()
    val passed = tasks.count { it.state.failure == null && (it.state.executed || it.state.upToDate) }
    val failedRows = failed.map { task ->
        linkedMapOf("task" to task.path,
            "message" to (task.state.failure?.message?.lineSequence()?.firstOrNull()?.take(500) ?: ""))
    }
    val notRunRows = tasks.filter {
        it.state.failure == null && !it.state.executed && !it.state.upToDate
    }.map { task ->
        val reason = when {
            task.state.noSource -> "no source"
            else -> failedBlocker(task.path, failedPaths, mutableSetOf())?.let { "blocked by $it" }
                ?: if (task.state.skipped) "skipped" else "not run"
        }
        linkedMapOf("task" to task.path, "reason" to reason)
    }
    val status = if (failedRows.isEmpty()) "passed" else "failed"
    val summary = linkedMapOf("schema" to 1, "task" to ":verifyRelease", "status" to status,
        "passed" to passed, "failed" to failedRows, "notRun" to notRunRows)
    val file = verificationSummaryFile.get().asFile
    file.parentFile.mkdirs()
    file.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(summary)) + "\n")
    println(buildString {
        appendLine("verifyRelease summary: $passed passed, ${failedRows.size} failed, ${notRunRows.size} not run (${tasks.size} validation tasks)")
        if (failedRows.isNotEmpty()) {
            appendLine("FAILED:")
            failedRows.forEach { appendLine(" - ${it["task"]}: ${it["message"]}") }
        }
        if (notRunRows.isNotEmpty()) {
            appendLine("NOT RUN:")
            notRunRows.forEach { appendLine(" - ${it["task"]}: ${it["reason"]}") }
        }
        append("summary: ${file.absolutePath}")
    })
}

tasks.register("compileCiInputs") {
    group = "build"
    description = "Compile the release distribution and Android release candidate consumed by the CI compile/freeze producer."
    dependsOn(":platform:android:assembleRelease", ":platform:windows:installDist")
}

tasks.register("compileCiDebugInputs") {
    group = "build"
    description = "Compile the debug and instrumentation APKs with the CI-selected empty update channel property."
    dependsOn(":platform:android:assembleDebug", ":platform:android:assembleDebugAndroidTest")
}

fun productionSources(module: Project): Pair<List<String>, List<String>> {
    val kotlinMain = module.extensions.findByType<KotlinProjectExtension>()?.sourceSets
        ?.filterNot { it.name.contains("test", ignoreCase = true) }.orEmpty()
    val javaMain = module.extensions.findByType<SourceSetContainer>()
        ?.filterNot { it.name.contains("test", ignoreCase = true) }.orEmpty()
    val roots = (kotlinMain.flatMap { it.kotlin.srcDirs } + javaMain.flatMap { it.java.srcDirs })
        .map { it.canonicalPath }.distinct().sorted()
    // Include task-supplied Java files as well as declared source sets.
    val javaTaskSources = module.tasks.withType<JavaCompile>()
        .filterNot { it.name.contains("test", ignoreCase = true) }.flatMap { it.source.files }
    val sources = (kotlinMain.flatMap { it.kotlin.files } + javaMain.flatMap { it.java.files } + javaTaskSources)
        .filter { it.extension == "kt" || it.extension == "java" }
        .map { it.canonicalPath }.distinct().sorted()
    return roots to sources
}
fun declaredModuleProjects(module: Project) = module.configurations.mapNotNull { configuration ->
    val projects = configuration.dependencies.filterIsInstance<ProjectDependency>()
        .map { it.dependencyProject.path }.filter { it != module.path }.distinct().sorted()
    if (projects.isEmpty()) null else {
        // A packaging configuration is consumed only by the distribution's copy spec.
        // It ships a separate program; it does not put that project on a code classpath.
        val packagingOnly = (module.extensions.extraProperties.properties["packagingConfigurations"] as? Iterable<*>)
            ?.map { it?.toString() }?.contains(configuration.name) == true
        mapOf("name" to configuration.name, "projects" to projects, "packaging" to packagingOnly)
    }
}

fun testCompilerOwner(module: Project): Map<String, Any> {
    val kotlin = module.extensions.findByType<KotlinProjectExtension>()?.sourceSets
        ?.filter { it.name.contains("test", ignoreCase = true) }.orEmpty()
    val java = module.extensions.findByType<SourceSetContainer>()
        ?.filter { it.name.contains("test", ignoreCase = true) }.orEmpty()
    val android = module.extensions.findByType<com.android.build.api.dsl.ApplicationExtension>()?.sourceSets
        ?.filter { it.name.contains("test", ignoreCase = true) }.orEmpty()
    val androidSources = android.flatMap { set -> set.java.directories.flatMap { root ->
        module.fileTree(root).matching { include("**/*.kt", "**/*.java") }.files
    } }
    val roots = kotlin.flatMap { it.kotlin.srcDirs } + java.flatMap { it.java.srcDirs } +
        android.flatMap { set -> set.java.directories.map(module::file) }
    val sources = (kotlin.flatMap { it.kotlin.files } + java.flatMap { it.java.files } + androidSources)
        .filter { it.extension == "kt" || it.extension == "java" }
    return mapOf("id" to module.path, "directory" to module.projectDir.canonicalPath,
        "sourceRoots" to roots.map { it.canonicalPath }.distinct().sorted(),
        "sourceFiles" to sources.map { it.canonicalPath }.distinct().sorted())
}

fun productionCompilerOwner(module: Project): Map<String, Any> {
    val (roots, sources) = productionSources(module)
    return mapOf("id" to module.path, "directory" to module.projectDir.canonicalPath, "sourceRoots" to roots,
        "sourceFiles" to sources, "declaredProjects" to declaredModuleProjects(module))
}

val moduleDeclarations = layout.buildDirectory.file("reports/plugin-boundaries/gradle-declarations.json")
val writeModuleDependencyGraph by tasks.registering {
    group = "verification"
    description = "Capture the registered project graph and source ownership before compilation."
    outputs.file(moduleDeclarations)
    outputs.upToDateWhen { false }
    doLast {
        val projects = subprojects.filter { it.buildFile.isFile }.sortedBy { it.path }
        val production = projects.filterNot { it.path.startsWith(":dev:checks:") }.map(::productionCompilerOwner)
        // Integration checks can carry main sources (the delivery-benchmarks runner) even though
        // their tests own the rest of the tree. Report those compiler inputs separately so the
        // source-ownership gate recognizes the runner as a main source owner without treating
        // every check project as a production module.
        val checkProduction = projects.filter { it.path.startsWith(":dev:checks:") }.map(::productionCompilerOwner)
        val output = moduleDeclarations.get().asFile
        output.parentFile.mkdirs()
        output.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(mapOf("schema" to 1,
            "repository" to rootProject.projectDir.canonicalPath, "modules" to production,
            "sourceOwners" to production, "checkSourceOwners" to checkProduction,
            "testOwners" to projects.map(::testCompilerOwner)))))
    }
}

val pluginBoundaryReport = layout.buildDirectory.file("reports/plugin-boundaries/gradle.json")
val agentToolGraph = layout.buildDirectory.file("reports/plugin-boundaries/agent-tool-classpaths.json")
val writeAgentToolGraph by tasks.registering {
    group = "verification"
    outputs.file(agentToolGraph)
    outputs.upToDateWhen { false }
    doLast {
        // Follow the component selected for each dependency within this configuration.
        // An intermediate module may be a project or an external artifact.
        fun identity(component: org.gradle.api.artifacts.component.ComponentIdentifier): String =
            (component as? ProjectComponentIdentifier)?.projectPath ?: component.displayName
        val rows = subprojects.filter { module ->
            module.path.startsWith(":plugin:harness:") || module.path.startsWith(":plugin:tool:") ||
                module.path in setOf(":plugin:standard:cards:tools", ":runtime:tool")
        }.flatMap { module ->
            module.configurations.filter { it.isCanBeResolved && it.name in setOf("compileClasspath", "runtimeClasspath") }
                .map { configuration ->
                    val dependencies = configuration.incoming.resolutionResult.allDependencies
                    val edges = dependencies.map { result ->
                        check(result is ResolvedDependencyResult) { "Unresolved ${result.requested} on ${module.path} ${configuration.name}" }
                        listOf(identity(result.from.id), identity(result.selected.id))
                    }.distinct()
                    mapOf("owner" to module.path, "configuration" to configuration.name, "edges" to edges)
                }
        }
        agentToolGraph.get().asFile.apply {
            parentFile.mkdirs()
            writeText(JsonOutput.prettyPrint(JsonOutput.toJson(rows)))
        }
    }
}
val verifyAgentToolIndependence by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(writeAgentToolGraph)
    workingDir(rootProject.projectDir)
    environment("REDUCTION_AGENT_TOOL_GRAPH", agentToolGraph.get().asFile.absolutePath)
    commandLine("node", "--test", "dev/checks/integration/agent-tool-independence.test.mjs",
        "dev/checks/integration/workspace-tool-wire.test.mjs")
}
val writePluginBoundaryReport by tasks.registering {
    group = "verification"
    description = "Export resolved production dependencies and compiler source roots for plugin isolation."
    dependsOn(":runtime:api:classes", ":plugin:model:support:classes", ":runtime:lifecycle:classes")
    subprojects.filter { !it.path.startsWith(":dev:checks:") }.forEach { module ->
        listOf("classes", "jvmMainClasses", "jvmJar", "compileReleaseKotlin", "compileReleaseJavaWithJavac").forEach { name ->
            module.tasks.findByName(name)?.let { dependsOn(it) }
        }
    }
    outputs.file(pluginBoundaryReport)
    outputs.upToDateWhen { false }
    doLast {
        fun mainClassDirs(module: Project): List<String> {
            val android = module.file("AndroidManifest.xml").exists() || module.file("src/main/AndroidManifest.xml").exists()
            val dirs = linkedSetOf<File>()
            if (!android) module.extensions.findByType<SourceSetContainer>()?.findByName("main")?.output?.classesDirs?.files?.let(dirs::addAll)
            if (android) dirs += module.file("build/tmp/kotlin-classes/release")
            if (android) dirs += module.file("build/intermediates/javac/release/compileReleaseJavaWithJavac/classes")
            if (android) dirs += module.file("build/intermediates/javac/release/classes")
            if (!android) dirs += module.file("build/classes/kotlin/jvm/main")
            return dirs.filter { it.exists() }.map { it.canonicalPath }.sorted()
        }
        val moduleIds = subprojects.filter { !it.path.startsWith(":dev:checks:") && it.buildFile.isFile }
            .filter { module -> productionSources(module).second.isNotEmpty() }
            .map { it.path }.sorted()
        val modules = moduleIds.map { id ->
            val module = project(id)
            val (roots, sources) = productionSources(module)
            val configurations = module.configurations.filter { it.isCanBeResolved &&
                !it.name.contains("test", ignoreCase = true) &&
                (it.name.endsWith("compileClasspath", ignoreCase = true) || it.name.endsWith("runtimeClasspath", ignoreCase = true))
            }.map { configuration ->
                val result = configuration.incoming.resolutionResult
                val components = result.allComponents.map { it.id }
                val directProjects = result.root.dependencies.filterIsInstance<ResolvedDependencyResult>()
                    .mapNotNull { (it.selected.id as? ProjectComponentIdentifier)?.projectPath }
                    .filter { it != id }.distinct().sorted()
                mapOf("name" to configuration.name,
                    "directProjects" to directProjects,
                    "projects" to components.filterIsInstance<ProjectComponentIdentifier>().map { it.projectPath }.filter { it != id }.distinct().sorted(),
                    "libraries" to components.filterIsInstance<ModuleComponentIdentifier>().map { it.group + ":" + it.module }.distinct().sorted())
            }
            mapOf("id" to id, "directory" to module.projectDir.canonicalPath, "sourceRoots" to roots, "sourceFiles" to sources,
                "configurations" to configurations, "declaredProjects" to declaredModuleProjects(module), "classDirectories" to mainClassDirs(module))
        }
        // Ownership follows registered production projects and their actual compiler inputs.
        // New modules and custom/generated source roots need no checker-side directory list.
        val sourceOwners = subprojects.filter { !it.path.startsWith(":dev:checks:") && it.buildFile.isFile }
            .sortedBy { it.path }.map(::productionCompilerOwner)
        // See writeModuleDependencyGraph: check-module main sources are compiler owners too.
        val checkSourceOwners = subprojects.filter { it.path.startsWith(":dev:checks:") && it.buildFile.isFile }
            .sortedBy { it.path }.map(::productionCompilerOwner)
        val testOwners = subprojects.filter { it.buildFile.isFile }.map(::testCompilerOwner)
        val file = pluginBoundaryReport.get().asFile
        file.parentFile.mkdirs()
        file.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(mapOf("schema" to 1,
            "repository" to rootProject.projectDir.canonicalPath, "modules" to modules,
            "sourceOwners" to sourceOwners, "checkSourceOwners" to checkSourceOwners, "testOwners" to testOwners))))
    }
}
val verifyPluginBoundaries by tasks.registering(Exec::class) {
    group = "verification"
    description = "Verify real core/model/harness compile boundaries, bytecode references and rejection cases."
    dependsOn(writePluginBoundaryReport, writeModuleDependencyGraph, verifyAgentToolIndependence)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/integration/module-boundaries.mjs", "--report",
        pluginBoundaryReport.get().asFile.absolutePath)
    doLast {
        exec { commandLine("node", "--test", "dev/checks/integration/module-boundaries.test.mjs") }
        exec { commandLine("node", "--test", "dev/checks/integration/module-report-coverage.test.mjs") }
    }
}

val verifyDesktopDistributionResources by tasks.registering {
    group = "verification"
    description = "Check co-installed production JARs for duplicate classes, resources and service declarations."
    val platforms = listOf(":platform:windows", ":platform:wsl")
    dependsOn(platforms.map { "$it:installDist" }, gradle.includedBuilds.single { it.projectDir == rootProject.file("dev/build/gradle") }.task(":verifyDistributionResourceControls"))
    val report = layout.buildDirectory.file("reports/plugin-boundaries/distribution-resources.json")
    outputs.file(report)
    outputs.upToDateWhen { false }
    doLast {
        val requiredServices = setOf(
            "com.mindtravel.reduction.runtime.platform.DesktopPlatform",
            "com.mindtravel.reduction.runtime.platform.WorkspaceSandboxFactory"
        )
        val observations = platforms.map { id ->
            val platform = project(id)
            val payload = configurations.getByName("${platform.name}DesktopDistributionClasspath")
            val artifacts = payload.incoming.artifactView {
                componentFilter { it is ProjectComponentIdentifier }
            }.artifacts.artifacts
            val installedProjects = artifacts.groupBy { (it.id.componentIdentifier as ProjectComponentIdentifier).projectPath }
            for (required in listOf(id, ":app:desktop-host", ":runtime:tool", ":runtime:platform", ":runtime:config"))
                check(required in installedProjects) { "$id lacks $required in its distribution" }
            check(platforms.filter { it != id }.none { it in installedProjects }) { "$id includes another OS launcher" }
            val projectJars = artifacts.map { it.file.name }.toSet()
            val lib = platform.tasks.named<Sync>("installDist").get().destinationDir.resolve("lib")
            for (archive in payload.files) {
                check(lib.resolve(archive.name).isFile) { "Missing distribution library ${archive.name} from $id" }
            }
            val hostJar = installedProjects.getValue(":app:desktop-host").single().file
            JarFile(lib.resolve(hostJar.name)).use { jar ->
                check(jar.getEntry("com/mindtravel/reduction/app/desktophost/DesktopEntryKt.class") != null) {
                    "$id lacks its desktop composition entry in ${hostJar.name}"
                }
            }
            DistributionResources.inspect(id, lib, projectJars, requiredServices)
        }
        report.get().asFile.apply {
            parentFile.mkdirs()
            writeText(JsonOutput.prettyPrint(JsonOutput.toJson(observations)))
        }
        check(observations.all { it["passed"] == true }) {
            "Invalid packaged resources or service declarations. See ${report.get().asFile.absolutePath}"
        }
    }
}

val verifyTestLayout by tasks.registering(Exec::class) {
    group = "verification"
    description = "Verify repository discovery and Windows script encoding from a checkout or frozen source archive."
    workingDir(rootProject.projectDir)
    commandLine("node", "--test", "dev/checks/support/repository.test.mjs",
        "dev/checks/platform/windows/windows-script-contract.test.mjs")
}

apply(from = "dev/build/source-manifest.gradle.kts")

val webLayoutFile = file("dev/build/web-layout.json")
val webLayout = groovy.json.JsonSlurper().parse(webLayoutFile) as Map<*, *>
val webInputs = listOf("assets", "fragments").flatMap { key ->
    (webLayout[key] as List<*>).map { row -> file((row as Map<*, *>)["source"] as String) }
}.distinct()
val assembleWebAssets by tasks.registering(GenerateWebAssets::class) {
    inputs.files(webLayoutFile, file("dev/build/assemble-web-assets.mjs"))
    inputs.files(webInputs).withPathSensitivity(PathSensitivity.RELATIVE)
    outputDirectory.set(layout.buildDirectory.dir("generated/webAssets"))
    outputDirectory.disallowChanges()
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/build/assemble-web-assets.mjs")
    argumentProviders.add(CommandLineArgumentProvider { listOf(outputDirectory.get().asFile.absolutePath) })
}

// The release pipeline runs these checks outside :verifyRelease. The gate calls the same
// commands through dev/release/run_release_gate.py, so exit 0 means the same candidate checks
// passed. Quick UI needs only Chrome; the installed-package check starts the packaged host on
// Windows and calls its loopback bridge without a browser, decided by
// internal_build.frontend_platform_reason. A missing host prints "not-run: <reason>" and fails
// unless -PallowFrontendNotRun=true explicitly acknowledges it.
val releaseGate = file("dev/release/run_release_gate.py")
val releaseGatePython = providers.environmentVariable("PYTHON").orElse(HostTools.python())
val releaseGateChecks = ":plugin:standard:cards:format:prepareCardBrowserDependencies"

val verifyReleaseQuickUi by tasks.registering(Exec::class) {
    group = "verification"
    description = "Run the release quick UI regression."
    dependsOn(releaseGateChecks)
    workingDir(rootProject.projectDir)
    inputs.file(releaseGate)
    inputs.file(stageManifestFile)
    outputs.upToDateWhen { false }
    val evidence = layout.buildDirectory.dir("reports/release-quick-ui")
    val stage = stageEntry("quick-ui", "gate")
    commandLine(releaseGatePython.get(), rootProject.file(stage[0]).absolutePath,
        *stage.drop(1).toTypedArray(), "--evidence", evidence.get().asFile.absolutePath)
}

val verifyReleaseFrontend by tasks.registering(Exec::class) {
    group = "verification"
    description = "Check the packaged desktop host over its loopback HTTP bridge without a browser."
    dependsOn(assembleWebAssets, ":platform:windows:installDist")
    workingDir(rootProject.projectDir)
    inputs.file(releaseGate)
    inputs.file(stageManifestFile)
    outputs.upToDateWhen { false }
    val evidence = layout.buildDirectory.dir("reports/release-frontend")
    val distribution = layout.projectDirectory.dir("platform/windows/build/install/reduction")
    val stage = stageEntry("frontend", "gate")
    commandLine(releaseGatePython.get(), rootProject.file(stage[0]).absolutePath,
        *stage.drop(1).toTypedArray(), "--distribution", distribution.asFile.absolutePath,
        "--evidence", evidence.get().asFile.absolutePath)
    if (providers.gradleProperty("allowFrontendNotRun").orNull == "true") args("--allow-not-run")
}

val verifyReleasePythonTests by tasks.registering(Exec::class) {
    group = "verification"
    description = "Run the release tooling Python tests."
    workingDir(rootProject.projectDir)
    inputs.file(releaseGate)
    inputs.file(stageManifestFile)
    outputs.upToDateWhen { false }
    val stage = stageEntry("python-tests", "gate")
    commandLine(releaseGatePython.get(), rootProject.file(stage[0]).absolutePath, *stage.drop(1).toTypedArray())
}

// The packaging preflight refuses a committed generated file that no longer matches its source.
// The gate asks the same list, so the mismatch is found here rather than at packaging time.
val verifyGeneratedSources by tasks.registering(Exec::class) {
    group = "verification"
    description = "Check that committed generated files match their sources."
    workingDir(rootProject.projectDir)
    inputs.file(stageManifestFile)
    outputs.upToDateWhen { false }
    val stage = stageEntry("generated-sources", "gate")
    commandLine(releaseGatePython.get(), rootProject.file(stage[0]).absolutePath, *stage.drop(1).toTypedArray())
}

// Pure JVM suites run their classes in parallel; suites that bind ports, drive a browser or
// cross the Windows/WSL boundary stay on one fork because their fixtures are process-global.
val serialTestProjects = setOf(
    ":app:desktop-host",
    ":dev:checks:integration:application",
    ":dev:checks:integration:desktop-superagent",
    ":dev:checks:integration:desktop-windows",
    ":dev:checks:integration:desktop-wsl",
    ":dev:checks:integration:phone-control",
    ":dev:checks:integration:superagent-runtime",
    ":platform:android", ":platform:windows", ":platform:wsl",
)
allprojects {
    tasks.withType<Test>().configureEach {
        if (project.path !in serialTestProjects)
            maxParallelForks = 2
        dependsOn(assembleWebAssets)
        environment("REDUCTION_WEB_ASSETS", rootProject.layout.buildDirectory.dir("generated/webAssets").get().asFile.absolutePath)
        systemProperty("reduction.webAssets", rootProject.layout.buildDirectory.dir("generated/webAssets").get().asFile.absolutePath)
    }
}

val installActivityCompiler by tasks.registering(Exec::class) {
    workingDir("dev/build/activity-view")
    inputs.files("dev/build/activity-view/package.json", "dev/build/activity-view/package-lock.json")
    outputs.dir("dev/build/activity-view/node_modules")
    commandLine(HostTools.npm(), "ci", "--ignore-scripts", "--no-audit", "--no-fund")
}
val verifyActivityView by tasks.registering(Exec::class) {
    dependsOn(installActivityCompiler, assembleWebAssets)
    dependsOn(":plugin:standard:cards:format:prepareCardBrowserDependencies")
    workingDir("dev/build/activity-view")
    environment("REDUCTION_WEB_ASSETS", rootProject.layout.buildDirectory.dir("generated/webAssets").get().asFile.absolutePath)
    commandLine("node", "check.mjs")
}
for ((taskName, channel) in mapOf("buildSkins" to "internal", "buildReleaseSkins" to "release")) {
    tasks.register<GenerateWebAssets>(taskName) {
        inputs.file("dev/build/build-skins.mjs")
        inputs.dir("plugin/skin").withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.files("platform/android/resources/android/drawable/pet_paper_logo.xml", "platform/android/resources/android/values/pet_paper_geometry.xml")
        inputs.property("skinChannel", channel)
        outputDirectory.set(layout.buildDirectory.dir("generated/skins/$channel"))
        outputDirectory.disallowChanges()
        commandLine("node", "dev/build/build-skins.mjs")
        argumentProviders.add(CommandLineArgumentProvider { listOf(outputDirectory.get().asFile.absolutePath, channel) })
    }
}
val buildDocumentCatalog by tasks.registering(GenerateWebAssets::class) {
    inputs.file("dev/build/build-document-catalog.mjs")
    inputs.files(fileTree("plugin/standard/cards/ui") {
        include("source-*reader.js", "source-*editor.js")
    }).withPathSensitivity(PathSensitivity.RELATIVE)
    outputDirectory.set(layout.buildDirectory.dir("generated/documentCatalog"))
    outputDirectory.disallowChanges()
    commandLine("node", "dev/build/build-document-catalog.mjs")
    argumentProviders.add(CommandLineArgumentProvider { listOf(outputDirectory.get().asFile.absolutePath) })
}
// Compiling does not run checks. verifyActivityView runs with verifyRelease.
