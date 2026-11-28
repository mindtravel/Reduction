import groovy.json.JsonOutput
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.compile.JavaCompile
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import com.mindtravel.reduction.buildlogic.GenerateWebAssets

plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.0.21" apply false
    id("org.jetbrains.kotlin.multiplatform") version "2.0.21" apply false
}

tasks.register("verifyRelease") {
    dependsOn(":platform:android:verifyConnectionContracts")
    group = "verification"
    description = "Run the Android, desktop and shared contracts required before publication."
    dependsOn("verifyTestLayout", "verifyPluginBoundaries", "verifyModelHarnessStates", ":platform:android:testReleaseUnitTest", ":platform:android:lintRelease",
        ":platform:windows:check", ":plugin:standard:cards:format:modelCheck")
}
gradle.projectsEvaluated {
    tasks.named("verifyRelease") {
        // Suites follow their actual owners, including tests split out of application/media.
        dependsOn(subprojects.filter { it.path != ":platform:android" }
            .flatMap { project -> project.tasks.matching { it.name == "test" || it.name == "jvmTest" }.toList() })
    }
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
    outputs.file(pluginBoundaryReport)
    outputs.upToDateWhen { false }
    doLast {
        val modules = listOf(":runtime:api", ":plugin:model:adapters", ":runtime:lifecycle", ":runtime:assembly").map { id ->
            val module = project(id)
            val kotlin = module.extensions.getByType<KotlinProjectExtension>()
            val kotlinMain = kotlin.sourceSets.filterNot { it.name.contains("test", ignoreCase = true) }
            val javaMain = module.extensions.findByType<SourceSetContainer>()
                ?.filterNot { it.name.contains("test", ignoreCase = true) }.orEmpty()
            val roots = (kotlinMain.flatMap { it.kotlin.srcDirs } + javaMain.flatMap { it.java.srcDirs })
                .map { it.canonicalPath }.distinct().sorted()
            // Task sources also catch a JavaCompile task supplied files without a SourceSet srcDir.
            val javaTaskSources = module.tasks.withType<JavaCompile>()
                .filterNot { it.name.contains("test", ignoreCase = true) }.flatMap { it.source.files }
            val sources = (kotlinMain.flatMap { it.kotlin.files } + javaMain.flatMap { it.java.files } + javaTaskSources)
                .map { it.canonicalPath }.distinct().sorted()
            val configurations = module.configurations.filter { it.isCanBeResolved &&
                !it.name.contains("test", ignoreCase = true) &&
                (it.name.endsWith("compileClasspath", ignoreCase = true) || it.name.endsWith("runtimeClasspath", ignoreCase = true))
            }.map { configuration ->
                val components = configuration.incoming.resolutionResult.allComponents.map { it.id }
                mapOf("name" to configuration.name,
                    "projects" to components.filterIsInstance<ProjectComponentIdentifier>().map { it.projectPath }.filter { it != id }.distinct().sorted(),
                    "libraries" to components.filterIsInstance<ModuleComponentIdentifier>().map { it.group + ":" + it.module }.distinct().sorted())
            }
            val classes = module.extensions.getByType<SourceSetContainer>().getByName("main").output.classesDirs.files
            mapOf("id" to id, "directory" to module.projectDir.canonicalPath, "sourceRoots" to roots, "sourceFiles" to sources,
                "configurations" to configurations, "classDirectories" to classes.map { it.canonicalPath }.sorted())
        }
        val file = pluginBoundaryReport.get().asFile
        file.parentFile.mkdirs()
        file.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(mapOf("schema" to 1,
            "repository" to rootProject.projectDir.canonicalPath, "modules" to modules))))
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
