import groovy.json.JsonOutput
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.compile.JavaCompile
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import com.mindtravel.reduction.buildlogic.GenerateWebAssets

plugins {
    id("com.mindtravel.reduction.buildlogic")
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.0.21" apply false
    id("org.jetbrains.kotlin.multiplatform") version "2.0.21" apply false
}

tasks.register("verifyRelease") {
    dependsOn(":platform:android:verifyConnectionContracts", ":platform:android:verifyUpdateContracts", ":data:verifyModelSettingsContract")
    group = "verification"
    description = "Run the Android, desktop and shared contracts required before publication."
    dependsOn("verifyTestLayout", "verifyPluginBoundaries", "verifyModelHarnessStates", ":platform:android:testReleaseUnitTest", ":platform:android:lintRelease",
        ":platform:windows:check", ":plugin:standard:cards:format:modelCheck", ":plugin:harness:superagent:core:verifyCoreBoundary",
        ":plugin:harness:superagent:runtime:verifyNativeSessions", ":plugin:harness:superagent:runtime:verifyWorkspaceRuntimeShutdown",
        ":plugin:harness:superagent:runtime:verifyManagementApi",
        ":plugin:harness:agent-company:jvm:verifyConversationDelivery",
        ":plugin:harness:agent-company:jvm:verifyFrozenMaterials",
        ":plugin:harness:agent-company:jvm:verifyShellExit",
        ":plugin:harness:agent-company:jvm:verifyWorkspaceManagement")
}
gradle.projectsEvaluated {
    tasks.named("verifyRelease") {
        // Suites follow their actual owners, including tests split out of application/media.
        dependsOn(subprojects.filter { it.path != ":platform:android" }
            .flatMap { project -> project.tasks.matching { it.name == "test" || it.name == "jvmTest" }.toList() })
    }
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

val verifyModelHarnessStates by tasks.registering(Exec::class) {
    group = "verification"
    description = "Compare generic Harness and production Chief observations to every documented model/session edge."
    dependsOn(":dev:checks:integration:application:modelHarnessCombinationCheck", ":platform:windows:modelHarnessChiefCheck")
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/model/model-combinations.mjs", "--observed",
        project(":dev:checks:integration:application").layout.buildDirectory.file("reports/model-combinations/observed.json").get().asFile.absolutePath,
        "--chief", project(":platform:windows").layout.buildDirectory.file("reports/model-harness/chief.json").get().asFile.absolutePath)
}

val pluginBoundaryReport = layout.buildDirectory.file("reports/plugin-boundaries/gradle.json")
val writePluginBoundaryReport by tasks.registering {
    group = "verification"
    description = "Export resolved production dependencies and compiler source roots for plugin isolation."
    dependsOn(":runtime:api:classes", ":plugin:model:adapters:classes", ":runtime:lifecycle:classes", ":runtime:assembly:classes")
    subprojects.filter { !it.path.startsWith(":dev:checks:") }.forEach { module ->
        listOf("classes", "jvmMainClasses", "jvmJar", "compileReleaseKotlin", "compileReleaseJavaWithJavac").forEach { name ->
            module.tasks.findByName(name)?.let { dependsOn(it) }
        }
    }
    outputs.file(pluginBoundaryReport)
    outputs.upToDateWhen { false }
    doLast {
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
                val components = configuration.incoming.resolutionResult.allComponents.map { it.id }
                mapOf("name" to configuration.name,
                    "projects" to components.filterIsInstance<ProjectComponentIdentifier>().map { it.projectPath }.filter { it != id }.distinct().sorted(),
                    "libraries" to components.filterIsInstance<ModuleComponentIdentifier>().map { it.group + ":" + it.module }.distinct().sorted())
            }
            mapOf("id" to id, "directory" to module.projectDir.canonicalPath, "sourceRoots" to roots, "sourceFiles" to sources,
                "configurations" to configurations, "classDirectories" to mainClassDirs(module))
        }
        // Ownership follows registered production projects and their actual compiler inputs.
        // New modules and custom/generated source roots need no checker-side directory list.
        val sourceOwners = subprojects.filter { !it.path.startsWith(":dev:checks:") && it.buildFile.isFile }
            .sortedBy { it.path }.map { module ->
                val (roots, sources) = productionSources(module)
                mapOf("id" to module.path, "directory" to module.projectDir.canonicalPath,
                    "sourceRoots" to roots, "sourceFiles" to sources)
            }
        val file = pluginBoundaryReport.get().asFile
        file.parentFile.mkdirs()
        file.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(mapOf("schema" to 1,
            "repository" to rootProject.projectDir.canonicalPath, "modules" to modules,
            "sourceOwners" to sourceOwners))))
    }
}
val verifyPluginBoundaries by tasks.registering(Exec::class) {
    group = "verification"
    description = "Verify real core/model/harness compile boundaries, bytecode references and rejection cases."
    dependsOn(writePluginBoundaryReport)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/integration/module-boundaries.mjs", "--report",
        pluginBoundaryReport.get().asFile.absolutePath)
    doLast {
        exec { commandLine("node", "--test", "dev/checks/integration/module-boundaries.test.mjs") }
        exec { commandLine("node", "--test", "dev/checks/integration/module-report-coverage.test.mjs") }
    }
}

val checkTestLayout by tasks.registering(Exec::class) {
    group = "verification"
    description = "Check test owner directories against the source layout."
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/support/check-layout.mjs")
}
val verifyTestLayout by tasks.registering(Exec::class) {
    group = "verification"
    description = "Verify repository discovery and the test layout checker's rejection cases."
    dependsOn(checkTestLayout)
    workingDir(rootProject.projectDir)
    commandLine("node", "--test", "dev/checks/support/repository.test.mjs",
        "dev/checks/support/check-layout.test.mjs")
}

apply(from = "dev/build/source-manifest.gradle.kts")

val webLayoutFile = file("dev/build/web-layout.json")
val webLayout = groovy.json.JsonSlurper().parse(webLayoutFile) as Map<*, *>
val webInputs = listOf("assets", "fragments").flatMap { key ->
    (webLayout[key] as List<*>).map { row -> file((row as Map<*, *>)["source"] as String) }
}.distinct()
val assembleWebAssets by tasks.registering(GenerateWebAssets::class) {
    dependsOn(":plugin:harness:superagent:panel:bundle")
    inputs.files(webLayoutFile, file("dev/build/assemble-web-assets.mjs"))
    inputs.files(webInputs).withPathSensitivity(PathSensitivity.RELATIVE)
    outputDirectory.set(layout.buildDirectory.dir("generated/webAssets"))
    outputDirectory.disallowChanges()
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/build/assemble-web-assets.mjs")
    argumentProviders.add(CommandLineArgumentProvider { listOf(outputDirectory.get().asFile.absolutePath) })
}

allprojects {
    tasks.withType<Test>().configureEach {
        dependsOn(assembleWebAssets)
        environment("REDUCTION_WEB_ASSETS", rootProject.layout.buildDirectory.dir("generated/webAssets").get().asFile.absolutePath)
        systemProperty("reduction.webAssets", rootProject.layout.buildDirectory.dir("generated/webAssets").get().asFile.absolutePath)
    }
}

val installActivityCompiler by tasks.registering(Exec::class) {
    workingDir("dev/build/activity-view")
    inputs.files("dev/build/activity-view/package.json", "dev/build/activity-view/package-lock.json")
    outputs.dir("dev/build/activity-view/node_modules")
    val npm = if (System.getProperty("os.name").startsWith("Windows")) "npm.cmd" else "npm"
    commandLine(npm, "ci", "--ignore-scripts", "--no-audit", "--no-fund")
}
val verifyWorkflowDocs by tasks.registering(Exec::class) {
    inputs.files("dev/checks/plugin/skill/check-role-docs.mjs", "docs/plugin/tool/agent-tools.md", "plugin/skill/resources/workflow/tools.json")
    commandLine("node", "dev/checks/plugin/skill/check-role-docs.mjs")
}

val verifyActivityView by tasks.registering(Exec::class) {
    dependsOn(installActivityCompiler, verifyWorkflowDocs, assembleWebAssets)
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
project(":platform:android").tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(verifyActivityView) }
project(":platform:windows").tasks.matching { it.name == "processResources" }.configureEach { dependsOn(verifyActivityView) }
