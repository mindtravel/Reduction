import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.LibraryElements
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins { kotlin("jvm") }

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.setSrcDirs(listOf("runner")) }
    sourceSets.test { kotlin.setSrcDirs(emptyList<String>()) }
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
val friendOwners = setOf(":app:desktop-host", ":plugin:standard:chat")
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
    implementation(project(":runtime:chat"))
    implementation(project(":runtime:config"))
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
    implementation(project(":plugin:harness:superagent:host"))
    implementation(project(":plugin:harness:superagent:desktop"))
    implementation(project(":plugin:model:support"))
    implementation(project(":plugin:model:deepseek"))
    implementation(project(":plugin:standard:cards"))
    implementation(project(":plugin:standard:cards:tools"))
    implementation(project(":plugin:standard:chat"))
    implementation(project(":plugin:standard:settings"))
    implementation(project(":plugin:standard:voice"))
    implementation(project(":plugin:tool:workspace"))
    implementation(project(":plugin:tool:support"))
    implementation(project(":app:desktop-host"))
    implementation("org.json:json:20240303")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    runtimeOnly("org.xerial:sqlite-jdbc:3.46.1.3")
    platformProject?.let { runtimeOnly(project(it)) }
}

// Every benchmark run keeps its own profile; the same variables the desktop launcher passes to the host.
val benchmarkProfile = layout.buildDirectory.dir("benchmark-profile")

val runDeliveryBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Drive the desktop SuperAgent with deepseek-flash and write a delivery verdict under dev/local/delivery-benchmarks/runs."
    dependsOn(tasks.named("classes"))
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.checks.deliverybenchmarks.DeliveryBenchmarkKt")
    environment("REDUCTION_CONFIG_DIR", benchmarkProfile.get().dir("config").asFile.absolutePath)
    environment("REDUCTION_DATA_DIR", benchmarkProfile.get().dir("data").asFile.absolutePath)
    environment("REDUCTION_TOOLS_DIR", benchmarkProfile.get().dir("tools").asFile.absolutePath)
    systemProperty("deliveryBenchmarkCases", providers.gradleProperty("cases").getOrElse("01-orca-research"))
    systemProperty("deliveryBenchmarkTimeoutMinutes", providers.gradleProperty("timeoutMinutes").getOrElse("40"))
    systemProperty("deliveryBenchmarkRunsRoot", rootProject.file("dev/local/delivery-benchmarks/runs").absolutePath)
    systemProperty("deliveryBenchmarkCasesFile", rootProject.file("dev/checks/integration/delivery-benchmarks/cases/cases.json").absolutePath)
    systemProperty("deliveryBenchmarkProjectRoot", rootProject.projectDir.absolutePath)
    systemProperty("file.encoding", "UTF-8")
    jvmArgs("-Dfile.encoding=UTF-8")
    // The credential is read inside this process from the file the operator names; it is never echoed.
    val authFile = providers.environmentVariable("REDUCTION_TEST_DEEPSEEK_AUTH_FILE")
    if (authFile.isPresent) environment("REDUCTION_TEST_DEEPSEEK_AUTH_FILE", authFile.get())
}
