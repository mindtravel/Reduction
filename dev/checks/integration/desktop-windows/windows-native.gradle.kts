import groovy.json.JsonOutput
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.java.TargetJvmVersion
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.artifacts.ProjectDependency

// Test class and resource outputs travel as ordinary, separately identifiable Gradle artifacts.
val baselineOnly = providers.gradleProperty("nativeTestScope").orNull == "baseline"
val baselineTestProjects = listOf(project, project(":platform:windows"), project(":app:desktop-host"), project(":app:desktop-superagent-host"))
val desktopTestProjects = if (baselineOnly) baselineTestProjects else baselineTestProjects +
    listOf(project(":platform:desktop-common"), project(":plugin:harness:superagent:desktop"), project(":dev:checks:integration:desktop-superagent"))
desktopTestProjects.filter { it != project }.forEach { evaluationDependsOn(it.path) }
val caseOwners = desktopTestProjects.filter { owner ->
    !owner.extensions.getByType<SourceSetContainer>().getByName("test").allSource.isEmpty
}
val nativeRuntime = configurations.create("windowsNativeTestClasspath") {
    isCanBeResolved = true
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 17)
    }
}
for (owner in caseOwners) {
    val artifactName = owner.path.trim(':').replace(':', '-') + "-native-tests"
    val capability = "com.mindtravel.reduction.verification:$artifactName"
    val sourceSet = owner.extensions.getByType<SourceSetContainer>().getByName("test")
    val caseJar = owner.tasks.register<Jar>("windowsNativeTestJar") {
        dependsOn(owner.tasks.named("testClasses"))
        archiveBaseName.set(artifactName)
        from(sourceSet.output)
        duplicatesStrategy = DuplicatesStrategy.FAIL
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
    owner.configurations.create("windowsNativeTestElements") {
        isCanBeResolved = false
        isCanBeConsumed = true
        extendsFrom(*owner.configurations.getByName("testRuntimeClasspath").extendsFrom
            .filterNot { it.name == "desktopIntegrationHostRuntime" }.toTypedArray())
        attributes {
            attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
            attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
            attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
            attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 17)
        }
        outgoing.capability("$capability:1")
        outgoing.artifact(caseJar)
    }
    val dependency = dependencies.project(mapOf("path" to owner.path)) as org.gradle.api.artifacts.ProjectDependency as ProjectDependency
    dependency.capabilities { requireCapability(capability) }
    dependencies.add(nativeRuntime.name, dependency)
}

val nativeScript = file("native_windows.py")
val nativeSuite = file("native-suite.json")
val nativeCheckpoint = providers.gradleProperty("nativeTestCheckpoint").orNull?.let { rootProject.file(it) }
val nativeWork = layout.buildDirectory.dir("windows-native-producer")
val nativeBundles = layout.buildDirectory.dir("windows-native-tests")
val python = providers.gradleProperty("nativeTestPython").orElse(
    if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3")
val productionTrace = rootProject.tasks.named("writeTraceVersion")
val windowsDist = project(":platform:windows").tasks.named<Sync>("installDist")
val distributionGraph = rootProject.configurations.named("windowsDesktopDistributionClasspath")
val web = rootProject.tasks.named("assembleWebAssets")

fun writeNativeSourceList(target: File) {
    val sources = productionTrace.get().inputs.files.files.toMutableSet()
    val fixtureProjects = nativeRuntime.incoming.resolutionResult.allDependencies
        .filterIsInstance<ResolvedDependencyResult>()
        .filter { d -> d.resolvedVariant.capabilities.any { it.name.endsWith("-test-fixtures") } }
        .mapNotNull { (it.selected.id as? ProjectComponentIdentifier)?.projectPath }.distinct().map { project(it) }
    fun addInputs(owner: Project, name: String) {
        sources += owner.buildFile
        val set = owner.extensions.findByType<SourceSetContainer>()?.findByName(name)
        set?.allSource?.files?.let(sources::addAll)
        (set?.extensions?.findByName("kotlin") as? SourceDirectorySet)?.files?.let(sources::addAll)
    }
    caseOwners.forEach { addInputs(it, "test") }
    fixtureProjects.forEach { addInputs(it, "testFixtures") }
    sources += listOf(nativeScript, file("native_input.py"), file("native_junit.py"), file("native_picture.py"), nativeSuite, file("windows-native.gradle.kts"))
    val names = sources.filter(File::isFile).map { it.relativeTo(rootDir).invariantSeparatorsPath }.distinct().sorted()
    target.parentFile.mkdirs()
    target.writeText(JsonOutput.toJson(names))
}

val captureNativeSources = tasks.register("captureWindowsNativeTestSources") {
    val captured = nativeWork.map { it.file("before.json") }
    outputs.file(captured)
    outputs.upToDateWhen { false }
    doLast {
        val names = nativeWork.get().file("before-inputs.json").asFile
        writeNativeSourceList(names)
        project.exec {
            commandLine(listOfNotNull(python.get(), "-B", nativeScript, "capture", rootDir, names, captured.get().asFile, nativeCheckpoint))
        }
    }
}
// These ordering edges only apply when preparing the native suite. They do not schedule additional tests.
rootProject.allprojects.forEach { owner ->
    owner.tasks.matching { it.name.startsWith("compile") || it.name.startsWith("process") ||
        it.name == "writeTraceVersion" || it.name == "assembleWebAssets" }.configureEach {
        mustRunAfter(captureNativeSources)
    }
}

tasks.register("prepareWindowsNativeTests") {
    group = "verification"
    description = "Seal all Windows desktop JUnit cases with their Gradle-resolved runtime and installed distribution."
    dependsOn(captureNativeSources, nativeRuntime, windowsDist, web)
    outputs.file(nativeBundles.map { it.file("latest.json") })
    outputs.upToDateWhen { false }
    doLast {
        fun artifacts(config: Configuration) = config.incoming.artifacts.artifacts.map { artifact ->
            val component = artifact.id.componentIdentifier
            val id = (component as? ProjectComponentIdentifier)?.projectPath ?: component.displayName
            val capabilities = artifact.variant.capabilities.map { it.name }
            mapOf("component" to id, "file" to artifact.file.absolutePath,
                "role" to when {
                    capabilities.any { it.endsWith("-native-tests") } -> "tests"
                    capabilities.any { it.endsWith("-test-fixtures") } -> "test-fixtures"
                    else -> "runtime"
                })
        }
        val work = nativeWork.get().asFile
        val after = work.resolve("after-inputs.json")
        writeNativeSourceList(after)
        val graph = work.resolve("resolved.json")
        val testClassDirectories = caseOwners.associate { owner ->
            owner.path to owner.extensions.getByType<SourceSetContainer>().getByName("test").output.classesDirs.files
                .filter(File::isDirectory).map { it.absolutePath }.sorted()
        }
        graph.writeText(JsonOutput.toJson(mapOf("classpath" to artifacts(nativeRuntime),
            "distribution" to artifacts(distributionGraph.get()), "baselineOnly" to baselineOnly,
            "testClassDirectories" to testClassDirectories)))
        project.exec {
            commandLine(listOfNotNull(python.get(), "-B", nativeScript, "prepare", rootDir, graph, work.resolve("before.json"),
                after, windowsDist.get().destinationDir.resolve("lib"),
                web.get().outputs.files.singleFile, nativeSuite, nativeBundles.get().asFile, nativeCheckpoint))
        }
    }
}
