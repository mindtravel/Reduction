plugins {
    kotlin("jvm")
    id("java-library")
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.setSrcDirs(listOf("test")) }
}
sourceSets.main { resources.srcDir("resources") }
sourceSets.test { resources.srcDir("test/resources") }

dependencies {
    api(project(":plugin:tool:workspace"))
    api(project(":plugin:standard:settings"))
    api(project(":runtime:assembly"))
    api(project(":runtime:loading"))
    api(project(":plugin:harness:agent-company"))
    api(project(":plugin:harness:superagent:adapter"))
    api(project(":plugin:standard:cards"))
    api(project(":plugin:standard:tasks"))
    implementation(project(":runtime:privacy"))
    implementation(project(":plugin:standard:chat"))
    implementation(project(":plugin:model:adapters"))
    implementation(project(":plugin:tool:calculator"))
    implementation(project(":plugin:tool:search"))
    implementation(project(":plugin:tool:article"))
    implementation("org.json:json:20240303")
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    implementation("com.google.code.gson:gson:2.10.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    testRuntimeOnly(project(":platform:windows"))
}

tasks.jar { archiveBaseName.set("agent-company-jvm") }

val desktopHostEvidence = layout.buildDirectory.dir("reports/superagent-desktop-host")
val conversationDeliveryEvidence = layout.buildDirectory.dir("reports/superagent-conversation-delivery")
val superagentManagementEvidence = layout.buildDirectory.dir("reports/superagent-management")
val workspaceCommandsEvidence = layout.buildDirectory.dir("reports/workspace-commands")
val shellExitEvidence = layout.buildDirectory.dir("reports/superagent-shell-exit")
tasks.test {
    systemProperty("superagentDesktopHostEvidence", desktopHostEvidence.get().asFile.absolutePath)
    systemProperty("conversationDeliveryEvidence", conversationDeliveryEvidence.get().asFile.absolutePath)
    outputs.dirs(desktopHostEvidence, conversationDeliveryEvidence)
    doFirst { delete(desktopHostEvidence, conversationDeliveryEvidence) }
    systemProperty("superagentManagementEvidence", superagentManagementEvidence.get().asFile.absolutePath)
    outputs.dir(superagentManagementEvidence)
    doFirst { delete(superagentManagementEvidence) }
    systemProperty("workspaceCommandsEvidence", workspaceCommandsEvidence.get().asFile.absolutePath)
    outputs.dir(workspaceCommandsEvidence)
    doFirst { delete(workspaceCommandsEvidence) }
    systemProperty("superagentShellExitEvidence", shellExitEvidence.get().asFile.absolutePath)
    outputs.dir(shellExitEvidence)
    doFirst { delete(shellExitEvidence) }
}

val verifyConversationDelivery by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/harness/superagent/verify-conversation-delivery.mjs",
        conversationDeliveryEvidence.get().asFile)
    inputs.dir(conversationDeliveryEvidence)
    inputs.files(rootProject.file("dev/checks/plugin/harness/superagent/verify-conversation-delivery.mjs"),
        rootProject.file("docs/plugin/harness/agent-company/superagent-conversation-delivery.md"),
        rootProject.file("dev/checks/support/model/documented-machine.mjs"),
        rootProject.file("dev/checks/support/model/model.mjs"))
}
tasks.check { dependsOn(verifyConversationDelivery) }
val verifyFrozenMaterials by tasks.registering(Exec::class) {
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/harness/superagent/verify-frozen-materials.mjs",
        desktopHostEvidence.get().asFile, desktopHostEvidence.get().file("materials-verified.json").asFile)
}
val verifyWorkspaceManagement by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/harness/superagent/verify-workspace-management.mjs",
        superagentManagementEvidence.get().asFile, layout.buildDirectory.file("reports/superagent-management-verified.json").get().asFile)
}
tasks.check { dependsOn(verifyFrozenMaterials, verifyWorkspaceManagement) }

val verifyShellExit by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(tasks.test)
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
tasks.check { dependsOn(verifyShellExit) }
