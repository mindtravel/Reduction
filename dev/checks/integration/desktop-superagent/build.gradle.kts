plugins { kotlin("jvm") }

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.setSrcDirs(emptyList<String>()) }
    sourceSets.test { kotlin.setSrcDirs(listOf("test")) }
}
sourceSets.main { resources.setSrcDirs(emptyList<String>()) }
sourceSets.test { resources.setSrcDirs(emptyList<String>()) }

val desktopOs = providers.systemProperty("os.name").get()
val platformProject = when {
    desktopOs.startsWith("Windows", ignoreCase = true) -> ":platform:windows"
    desktopOs.equals("Linux", ignoreCase = true) -> ":platform:wsl"
    desktopOs.startsWith("Mac", ignoreCase = true) -> ":platform:macos"
    else -> null
}

val desktopIntegrationHostRuntime = configurations.create("desktopIntegrationHostRuntime") {
    isCanBeResolved = false
    isCanBeConsumed = false
}
configurations.testRuntimeClasspath { extendsFrom(desktopIntegrationHostRuntime) }

dependencies {
    implementation(project(":plugin:skill"))
    testImplementation(project(":runtime:platform"))
    testImplementation(project(":logging:runtime-adapter"))
    testImplementation(project(":app:desktop-host"))
    testImplementation(project(":app:desktop-superagent-host"))
    testImplementation(project(":data"))
    testImplementation(project(":logging:audit"))
    testImplementation(project(":logging:diagnostics"))
    testImplementation(project(":runtime:api"))
    testImplementation(project(":runtime:chat"))
    testImplementation(project(":runtime:lifecycle"))
    testImplementation(project(":runtime:loading"))
    testImplementation(project(":runtime:permissions"))
    testImplementation(project(":runtime:workspace"))
    testImplementation(project(":runtime:tool"))
    testImplementation(project(":plugin:harness:shared"))
    testImplementation(project(":plugin:harness:superagent:runtime"))
    testImplementation(project(":plugin:model:support"))
    testImplementation(project(":plugin:model:deepseek"))
    testImplementation(project(":plugin:standard:cards"))
    testImplementation(project(":plugin:standard:cards:tools"))
    testImplementation(project(":plugin:standard:chat"))
    testImplementation(project(":plugin:standard:settings"))
    testImplementation(project(":plugin:standard:voice"))
    testImplementation(project(":plugin:tool:workspace"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    testImplementation("org.apache.pdfbox:pdfbox:3.0.8")
    testRuntimeOnly("org.xerial:sqlite-jdbc:3.46.1.3")
    platformProject?.let { add(desktopIntegrationHostRuntime.name, project(it)) }
}

val desktopHostEvidence = layout.buildDirectory.dir("reports/superagent-desktop-host")
val conversationDeliveryEvidence = layout.buildDirectory.dir("reports/superagent-conversation-delivery")
val workspaceCommandsEvidence = layout.buildDirectory.dir("reports/workspace-commands")
val shellExitEvidence = layout.buildDirectory.dir("reports/superagent-shell-exit")
val superagentManagementEvidence = layout.buildDirectory.dir("reports/superagent-management")
val desktopIntegrationTest = tasks.named<Test>("test") {
    inputs.property("desktopTestOs", desktopOs)
    val deviceState = File(temporaryDir, "device")
    environment("REDUCTION_ROOT", deviceState.absolutePath)
    environment("REDUCTION_CONFIG_DIR", File(deviceState, "config").absolutePath)
    environment("REDUCTION_DATA_DIR", File(deviceState, "data").absolutePath)
    environment("REDUCTION_TOOLS_DIR", File(deviceState, "tools").absolutePath)
    doFirst {
        requireNotNull(platformProject) { "SuperAgent desktop integration requires Windows, macOS or Linux/WSL" }
        delete(deviceState)
        deviceState.mkdirs()
        if (platformProject == ":platform:macos") {
            copy {
                from(rootProject.file("platform/macos/workspace.py"))
                into(deviceState.resolve("platform/macos"))
            }
        }
    }
    systemProperty("superagentDesktopHostEvidence", desktopHostEvidence.get().asFile.absolutePath)
    systemProperty("conversationDeliveryEvidence", conversationDeliveryEvidence.get().asFile.absolutePath)
    outputs.dirs(desktopHostEvidence, conversationDeliveryEvidence)
    doFirst { delete(desktopHostEvidence, conversationDeliveryEvidence) }
    systemProperty("workspaceCommandsEvidence", workspaceCommandsEvidence.get().asFile.absolutePath)
    outputs.dir(workspaceCommandsEvidence)
    doFirst { delete(workspaceCommandsEvidence) }
    systemProperty("superagentShellExitEvidence", shellExitEvidence.get().asFile.absolutePath)
    outputs.dir(shellExitEvidence)
    doFirst { delete(shellExitEvidence) }
}

val verifyConversationDelivery by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(desktopIntegrationTest)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/harness/superagent/verify-conversation-delivery.mjs",
        conversationDeliveryEvidence.get().asFile)
    inputs.dir(conversationDeliveryEvidence)
    inputs.files(rootProject.file("dev/checks/plugin/harness/superagent/verify-conversation-delivery.mjs"),
        rootProject.file("docs/plugin/harness/agent-company/superagent-conversation-delivery.md"),
        rootProject.file("dev/checks/support/model/documented-machine.mjs"),
        rootProject.file("dev/checks/support/model/model.mjs"))
}
val verifyFrozenMaterials by tasks.registering(Exec::class) {
    dependsOn(desktopIntegrationTest)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/harness/superagent/verify-frozen-materials.mjs",
        desktopHostEvidence.get().asFile, desktopHostEvidence.get().file("materials-verified.json").asFile)
}

val verifyShellExit by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(desktopIntegrationTest)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/harness/superagent/verify-shell-exit.mjs", shellExitEvidence.get().asFile)
    inputs.dir(shellExitEvidence)
    inputs.files(
        rootProject.file("dev/checks/plugin/harness/superagent/verify-shell-exit.mjs"),
        rootProject.file("docs/plugin/harness/agent-company/superagent-tools.md"),
        rootProject.file("dev/checks/support/model/documented-machine.mjs"),
        rootProject.file("dev/checks/support/model/model.mjs")
    )
}
tasks.named("check") { dependsOn(verifyConversationDelivery, verifyFrozenMaterials, verifyShellExit) }

// Workspace management is checked against the real SQLite store, so it runs here with :data.
desktopIntegrationTest.configure {
    systemProperty("superagentManagementEvidence", superagentManagementEvidence.get().asFile.absolutePath)
    outputs.dir(superagentManagementEvidence)
    doFirst { delete(superagentManagementEvidence) }
}
val verifyWorkspaceManagement by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(desktopIntegrationTest)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/harness/superagent/verify-workspace-management.mjs",
        superagentManagementEvidence.get().asFile, layout.buildDirectory.file("reports/superagent-management-verified.json").get().asFile)
}
tasks.check { dependsOn(verifyWorkspaceManagement) }
