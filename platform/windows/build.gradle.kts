plugins {
    id("org.jetbrains.kotlin.jvm")
    distribution
}

dependencies {
    implementation(project(":runtime:platform"))
    implementation(project(":platform:desktop-common"))
    implementation(project(":runtime:api"))
    implementation(project(":runtime:loading"))
    implementation(project(":runtime:permissions"))
    implementation("org.json:json:20240303")
    runtimeOnly(project(":platform:relay-supervisor"))
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") {
        kotlin.setSrcDirs(listOf("src"))
        resources.setSrcDirs(listOf("resources"))
    }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
}
tasks.processResources {
    from(rootProject.tasks.named("writeTraceVersion"))
    filePermissions { unix("rw-r--r--") }
}
tasks.jar { archiveBaseName.set("desktop") }

apply(from = rootProject.file("dev/build/desktop-distribution.gradle.kts"))

// The development launcher reads all installed skins before the distribution resources.
tasks.named<JavaExec>("run") {
    environment("REDUCTION_ROOT", providers.environmentVariable("REDUCTION_ROOT").getOrElse(rootDir.absolutePath))
    classpath = files(rootProject.tasks.named("buildSkins")) + classpath
}
val startupPlatform = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "windows" else "wsl"
val desktopStartupPerformance by tasks.registering(Exec::class) {
    group = "verification"
    description = "Measure desktop startup timing; run explicitly, not in the deterministic release gate."
    dependsOn(":platform:$startupPlatform:installDist",":dev:checks:integration:desktop-windows:testClasses",":plugin:standard:cards:format:prepareCardBrowserDependencies")
    workingDir(rootProject.projectDir)
    commandLine("node","tests/platform/windows/startup/performance.mjs")
}
// Startup timing depends on the machine and load. The release gate keeps only checks whose
// verdict is reproducible from the same source; run this task explicitly for performance work.


tasks.named("compileTestKotlin") {
    dependsOn(":dev:checks:integration:desktop-windows:compileTestKotlin", ":app:desktop-host:compileTestKotlin")
}
tasks.check { dependsOn(":dev:checks:integration:desktop-windows:check") }
