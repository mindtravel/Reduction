import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm")
    id("java-library")
    id("java-test-fixtures")
}

kotlin {
    jvmToolchain(17)
    compilerOptions.moduleName.set("superagent-core")
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir(rootProject.file("tests/plugin/harness/superagent/core/test")) }
    sourceSets.named("testFixtures") { kotlin.srcDir(rootProject.file("tests/plugin/harness/superagent/core/fixtures/superagent")) }
}
sourceSets.main { resources.srcDir("resources") }
sourceSets.named("testFixtures") { resources.srcDir(rootProject.file("tests/plugin/harness/superagent/core/fixtures/resources")) }

dependencies {
    // JSONObject is part of the native record codec's public signature.
    api("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
    testFixturesImplementation("junit:junit:4.13.2")
}

tasks.jar { archiveBaseName.set("superagent-core") }

val coreBoundaryReport = layout.buildDirectory.file("reports/core-boundary.json")
val verifyCoreBoundary by tasks.registering {
    dependsOn(tasks.classes)
    inputs.file(buildFile)
    inputs.files(sourceSets.main.get().allSource)
    inputs.files(configurations.compileClasspath)
    inputs.property("productionCompilerArguments",tasks.named<KotlinCompile>("compileKotlin").map { it.compilerOptions.freeCompilerArgs.get() })
    outputs.file(coreBoundaryReport)
    doLast {
        val projectDependencies = configurations.compileClasspath.get().incoming.resolutionResult.allComponents
            .mapNotNull { it.id as? ProjectComponentIdentifier }.filter { it.projectPath != project.path }
        check(projectDependencies.isEmpty()) { "Core must not compile against application or platform projects: $projectDependencies" }
        val artifacts = configurations.compileClasspath.get().resolvedConfiguration.resolvedArtifacts
        val allowed = setOf("org.jetbrains.kotlin:kotlin-stdlib", "org.jetbrains:annotations", "org.json:json")
        check(artifacts.all { "${it.moduleVersion.id.group}:${it.name}" in allowed }) {
            "Unexpected Core compile dependency: ${artifacts.map { it.moduleVersion.id }}"
        }
        val sources = kotlin.sourceSets.main.get().kotlin.files.sortedBy { it.path }
        check(sources.isNotEmpty() && sources.all { it.canonicalFile.toPath().startsWith(projectDir.canonicalFile.toPath()) })
        val previousSources = listOf("plugin/harness/agent-company/src/superagent/core",
            "plugin/harness/superagent-core/src", "plugin/harness/superagent/runtime/src/superagent/core")
        check(previousSources.none { dir ->
            rootProject.file(dir).walkTopDown().any { it.isFile && it.extension == "kt" }
        }) {
            "A second SuperAgent Core source tree is present"
        }
        check(tasks.named<KotlinCompile>("compileKotlin").get().compilerOptions.freeCompilerArgs.get().none { it.startsWith("-Xfriend-paths") }) {
            "Production Core must not use friend paths"
        }
        val report = mapOf(
            "module" to project.path, "productionProjectDependencies" to projectDependencies.map { it.displayName },
            "compileDependencies" to artifacts.map { it.moduleVersion.id.toString() }.sorted(),
            "sources" to sources.map { it.relativeTo(rootProject.projectDir).invariantSeparatorsPath },
            "classes" to sourceSets.main.get().output.classesDirs.files.map { it.relativeTo(rootProject.projectDir).invariantSeparatorsPath }.sorted()
        )
        coreBoundaryReport.get().asFile.apply {
            parentFile.mkdirs()
            writeText(groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(report)))
        }
    }
}
tasks.check { dependsOn(verifyCoreBoundary) }
