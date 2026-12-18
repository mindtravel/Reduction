import java.nio.file.Files

plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
    application
}

application {
    mainClass.set("com.mindtravel.reduction.app.desktophost.DesktopEntryKt")
}

sourceSets.main {
    kotlin.setSrcDirs(listOf("src"))
    resources.setSrcDirs(listOf("resources"))
}



sourceSets.test { kotlin.setSrcDirs(listOf("test")) }

dependencies {
    api(project(":runtime:platform"))
    api(project(":app:desktop-common"))
    testRuntimeOnly(project(":app:desktop-superagent-host"))
    implementation(project(":logging:runtime-adapter"))
    testImplementation("junit:junit:4.13.2")
    testImplementation(testFixtures(project(":plugin:standard:voice")))
    testImplementation(project(":plugin:harness:superagent:core"))
    implementation(project(":runtime:api"))
    implementation(project(":runtime:tool"))
    implementation(project(":runtime:lifecycle"))
    implementation(project(":runtime:loading"))
    implementation(project(":runtime:permissions"))
    implementation(project(":plugin:standard:cards:privacy"))
    implementation(project(":data"))
    implementation(project(":logging"))
    implementation(project(":plugin:standard:chat"))
    implementation(project(":plugin:standard:cards"))
    implementation(project(":plugin:standard:tasks"))
    implementation(project(":plugin:standard:voice"))
    implementation(project(":plugin:standard:settings"))
    implementation(project(":plugin:model:support"))
    implementation(project(":plugin:device:desktop-capture"))
    runtimeOnly(project(":plugin:model:deepseek"))
    runtimeOnly(project(":plugin:model:completions"))
    runtimeOnly(project(":plugin:model:messages"))
    runtimeOnly(project(":plugin:model:codex"))
    runtimeOnly(project(":plugin:model:orca"))
    implementation(project(":plugin:standard:ui"))
    implementation(project(":plugin:tool:workspace"))
    implementation(project(":plugin:tool:search"))
    runtimeOnly(project(":plugin:tool:article"))
    runtimeOnly(project(":plugin:tool:github"))
    implementation(project(":plugin:tool:zhihu"))
    implementation(project(":plugin:tool:support"))
    runtimeOnly(project(":plugin:device:mika"))
    runtimeOnly(project(":plugin:device:tailscale"))
    compileOnly("androidx.annotation:annotation-jvm:1.8.1")
    implementation("org.xerial:sqlite-jdbc:3.46.1.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.json:json:20240303")
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    implementation("com.google.code.gson:gson:2.10.1")
    implementation(project(":logging:audit"))
    implementation(project(":plugin:skill"))
    implementation(project(":runtime:workspace"))
    implementation(project(":runtime:chat"))
    implementation(project(":plugin:standard:cards:tools"))
    implementation(project(":plugin:harness:shared"))
}

kotlin {
    jvmToolchain(17)
}

val appVersionFile = rootProject.file("dev/release/version.properties")
val appDisplayVersion = providers.gradleProperty("appDisplayVersion").orElse(
    providers.gradleProperty("appVersionName").orElse(providers.provider {
        appVersionFile.readLines().firstNotNullOfOrNull { line ->
            line.split("=", limit = 2).takeIf { it.size == 2 && it[0].trim() == "versionName" }?.get(1)?.trim()
        } ?: error("Missing versionName in ${appVersionFile.name}")
    })
)

tasks.processResources {
    filePermissions { unix("rw-r--r--") }
    from(rootProject.tasks.named("buildReleaseSkins"))
    from(rootProject.tasks.named("buildDocumentCatalog"))
    val mcpRoot = rootProject.file("plugin/tool/mcp")
    from(mcpRoot) { into("mcp"); exclude("node_modules/**") }
    inputs.property("appDisplayVersion", appDisplayVersion)
    doLast {
        destinationDir.resolve("reduction-app-version.txt").writeText(appDisplayVersion.get() + "\n")
        val files = fileTree(mcpRoot) { include("**/*"); exclude("node_modules/**") }.files.sortedBy { it.path }.map { it.relativeTo(mcpRoot).path.replace('\\', '/') }
        destinationDir.resolve("mcp-files.txt").writeText(files.joinToString("\n") + "\n")
    }
}

tasks.jar { archiveBaseName.set("desktop-host") }


tasks.withType<Test>().configureEach {
    doFirst {
        val profile = Files.createTempDirectory(temporaryDir.toPath(), "profile-").toFile()
        for ((key, child) in mapOf("REDUCTION_CONFIG_DIR" to "config", "REDUCTION_DATA_DIR" to "data",
                "REDUCTION_TOOLS_DIR" to "tools")) {
            environment(key, profile.resolve(child).apply { mkdirs() }.absolutePath)
        }
        systemProperty("user.home", profile.resolve("home").apply { mkdirs() }.absolutePath)
    }
}

// DesktopUpdateRoutesTest checks the paired-computer update edges in-process, including the
// install placement receipt it asks the Python preflight to write.
val rewriteTrace = layout.buildDirectory.file("rewrite-trace.json")
val desktopTestPlatform = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "windows" else "wsl"
tasks.named<Test>("test") {
    dependsOn(":platform:$desktopTestPlatform:installDist")
    systemProperty("reduction.desktopDistribution",
        rootProject.layout.projectDirectory.dir("platform/$desktopTestPlatform/build/install/reduction").asFile.absolutePath)
    inputs.files(rootProject.file("dev/checks/dev/release/desktop-update-state.test.mjs"),
        rootProject.file("docs/platform/android/update.md"),
        rootProject.file("dev/release/update_placement.py"),
        rootProject.file("dev/release/test_update_placement.py"))
    environment("REDUCTION_REWRITE_TRACE", rewriteTrace.get().asFile.absolutePath)
    doFirst { rewriteTrace.get().asFile.delete() }
}
val verifySelectedDesktop by tasks.registering(Exec::class) {
    group = "verification"; dependsOn(tasks.test); workingDir(rootProject.projectDir)
    commandLine("node", rootProject.file("dev/checks/app/desktop-host/selected-desktop.mjs"),
        layout.buildDirectory.file("test-results/test/TEST-com.mindtravel.reduction.app.desktophost.host.SelectedDesktopTest.xml").get().asFile.absolutePath)
}
val verifySlideAi by tasks.registering(Exec::class) {
    group = "verification"; dependsOn(tasks.test); workingDir(rootProject.projectDir)
    commandLine("node", rootProject.file("dev/checks/plugin/standard/cards/slide-ai.mjs"), rewriteTrace.get().asFile.absolutePath)
}
val verifyMcpTraces by tasks.registering {
    group = "verification"; dependsOn(tasks.test, ":dev:checks:integration:superagent-runtime:test")
    doLast {
        for (script in listOf("voice.mjs", "auth.mjs", "key.mjs", "capabilities.mjs")) project.exec {
            workingDir(rootProject.projectDir); commandLine("node", rootProject.file("dev/checks/plugin/tool/mcp/$script"))
        }
    }
}
tasks.named("check") { dependsOn(verifySelectedDesktop, verifySlideAi, verifyMcpTraces) }
