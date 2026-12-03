import java.nio.file.Files
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.LibraryElements
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins { kotlin("jvm") }

kotlin {
    jvmToolchain(17)
    sourceSets.test { kotlin.setSrcDirs(listOf("test")) }
}
sourceSets.test { resources.setSrcDirs(listOf("test/resources")) }

val desktopOs = providers.systemProperty("os.name").get()
val platformProject = when {
    desktopOs.startsWith("Windows", ignoreCase = true) -> ":platform:windows"
    desktopOs.equals("Linux", ignoreCase = true) -> ":platform:wsl"
    else -> null
}
val desktopIntegrationHostRuntime = configurations.create("desktopIntegrationHostRuntime") {
    isCanBeResolved = false
    isCanBeConsumed = false
}
configurations.testRuntimeClasspath { extendsFrom(desktopIntegrationHostRuntime) }

dependencies {
    testImplementation(project(":runtime:platform"))
    testImplementation(project(":logging:runtime-adapter"))
    testImplementation(testFixtures(project(":plugin:standard:cards")))
    testImplementation(project(":runtime:api"))
    testImplementation(project(":app:assembly"))
    testImplementation(project(":runtime:lifecycle"))
    testImplementation(project(":runtime:loading"))
    testImplementation(project(":runtime:permissions"))
    testImplementation(project(":plugin:standard:cards:privacy"))
    testImplementation(project(":data"))
    testImplementation(project(":logging"))
    testImplementation(project(":plugin:standard:chat"))
    testImplementation(project(":plugin:standard:agent-company"))
    testImplementation(project(":plugin:standard:cards"))
    testImplementation(project(":plugin:standard:tasks"))
    testImplementation(project(":plugin:standard:voice"))
    testImplementation(project(":plugin:standard:settings"))
    testImplementation(project(":plugin:model:support"))
    testImplementation(project(":plugin:model:deepseek"))
    testImplementation(project(":plugin:model:chatgpt"))
    testImplementation(project(":plugin:model:chatgpt-dot"))
    testImplementation(project(":plugin:standard:ui"))
    testImplementation(project(":plugin:tool:workspace"))
    testImplementation(project(":plugin:harness:superagent:desktop"))
    testImplementation(project(":plugin:tool:search"))
    testImplementation(project(":plugin:tool:github"))
    testImplementation(project(":plugin:tool:zhihu"))
    testImplementation(project(":plugin:tool:support"))
    testImplementation(project(":plugin:harness:superagent:host"))
    testImplementation(project(":plugin:harness:legacy:host"))
    testImplementation(project(":plugin:harness:opencode"))
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    testImplementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    testImplementation("org.json:json:20240303")
    testImplementation("org.apache.pdfbox:pdfbox:3.0.8")
    testImplementation("com.google.code.gson:gson:2.10.1")
    testImplementation("junit:junit:4.13.2")
    testCompileOnly(project(":platform:windows"))
    testImplementation(project(":platform:desktop-common"))
    testImplementation(project(":app:desktop-host"))
    testImplementation(project(":plugin:device:desktop-capture"))
    testImplementation(project(":runtime:chat"))
    testImplementation(project(":runtime:workspace"))
    testImplementation(project(":plugin:standard:cards:tools"))
    testImplementation(project(":plugin:harness:shared"))
    testImplementation(project(":plugin:harness:legacy:core"))
    testImplementation(project(":plugin:harness:legacy:node"))
    testImplementation(project(":plugin:harness:superagent:core"))
    testImplementation(project(":plugin:harness:superagent:runtime"))
    testRuntimeOnly(project(":plugin:device:mika"))
}

platformProject?.let { dependencies { add(desktopIntegrationHostRuntime.name, project(it)) } }
if (platformProject != ":platform:windows") {
    // Windows-only worker classes stay directly callable, but the host platform comes from the WSL JAR.
    evaluationDependsOn(":platform:windows")
    val windowsClasses = project(":platform:windows")
        .extensions.getByType<org.gradle.api.tasks.SourceSetContainer>().getByName("main").output.classesDirs
    dependencies { testRuntimeOnly(files(windowsClasses)) }
}

// These contracts exercise internal collaborators through the same application entry points.
val friendOwners = setOf(":app:desktop-host", ":platform:windows", ":plugin:harness:legacy:host", ":plugin:harness:opencode", ":app:assembly", ":plugin:standard:chat")
configurations.testCompileClasspath {
    attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
}
val friendJars = configurations.testCompileClasspath.get().incoming.artifactView {
    componentFilter { it is ProjectComponentIdentifier && it.projectPath in friendOwners }
}.files
tasks.named<KotlinCompile>("compileTestKotlin") {
    dependsOn(friendJars)
    compilerOptions.freeCompilerArgs.add(provider {
        "-Xfriend-paths=" + friendJars.files.sortedBy { it.path }.joinToString(",") { it.absolutePath }
    })
}
val desktopSuperAgentEvidence = layout.buildDirectory.dir("reports/superagent-desktop-entry")
tasks.test {
    systemProperty("desktopSuperAgentEvidence", desktopSuperAgentEvidence.get().asFile.absolutePath)
    outputs.dir(desktopSuperAgentEvidence)
    doFirst { delete(desktopSuperAgentEvidence) }
}

val verifySuperAgentDesktopEntry by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    val report = desktopSuperAgentEvidence.get().asFile
    commandLine("node", "dev/checks/platform/windows/superagent-desktop-entry.mjs", report, report.resolve("verified.json"))
    inputs.dir(report)
    inputs.files(rootProject.file("dev/checks/platform/windows/superagent-desktop-entry.mjs"),
        rootProject.file("docs/platform/windows/superagent-workspaces.md"),
        rootProject.file("docs/plugin/harness/agent-company/superagent-assistant-tools.md"),
        rootProject.file("docs/plugin/harness/agent-company/superagent-tools.md"),
        rootProject.file("docs/plugin/harness/agent-company/superagent-conversation-delivery.md"),
        rootProject.file("dev/checks/support/model/documented-machine.mjs"),
        rootProject.file("dev/checks/support/model/model.mjs"))
}
tasks.check { dependsOn(verifySuperAgentDesktopEntry) }

// Exercise the same production services as the native distribution for this JVM.
val deepSeekDesktopOs = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "windows" else "wsl"
evaluationDependsOn(":platform:$deepSeekDesktopOs")
val deepSeekDistribution = rootProject.configurations.named("${deepSeekDesktopOs}DesktopDistributionClasspath")
val deepSeekJUnit = configurations.testRuntimeClasspath.get().incoming.artifactView {
    componentFilter { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier && it.group in setOf("junit", "org.hamcrest") }
}.files

tasks.register<JavaExec>("runSuperAgentDeepSeekConcurrency") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = files(sourceSets["test"].output, deepSeekDistribution, deepSeekJUnit)
    mainClass.set("com.mindtravel.reduction.checks.desktopwindows.integration.workflow.SuperAgentDesktopEntryTest\$LiveDelegation")
    val report = layout.buildDirectory.file("reports/superagent-deepseek-concurrency/live-result.json")
    doFirst {
        delete(report.get().asFile)
        args("--deepseek", report.get().asFile.absolutePath)
    }
}

tasks.register<JavaExec>("runWorkspacePreviewParity") {
    group = "verification"
    val distribution = project(":platform:$deepSeekDesktopOs").tasks.named<Sync>("installDist")
    dependsOn(tasks.testClasses, distribution)
    classpath = files(sourceSets["test"].output, deepSeekDistribution, deepSeekJUnit)
    mainClass.set("com.mindtravel.reduction.checks.desktopwindows.integration.workflow.WorkspacePreviewParity")
    doFirst {
        args(rootProject.file("dev/checks/integration/workspace-preview-parity.mjs").absolutePath,
            distribution.get().destinationDir.absolutePath,
            javaLauncher.get().executablePath.asFile.absolutePath,
            layout.buildDirectory.dir("reports/workspace-preview-parity").get().asFile.absolutePath)
    }
}

val verifySuperAgentWorkspaceUi by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(verifySuperAgentDesktopEntry, rootProject.tasks.named("assembleWebAssets"),
        ":plugin:standard:cards:format:prepareCardBrowserDependencies")
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/standard/ui/superagent-workspace-contract.mjs",
        "--traces", desktopSuperAgentEvidence.get().asFile,
        "--evidence", layout.buildDirectory.dir("reports/superagent-workspace-ui").get().asFile)
    inputs.dir(desktopSuperAgentEvidence)
    inputs.files(rootProject.file("dev/checks/plugin/standard/ui/superagent-workspace-contract.mjs"),
        rootProject.file("docs/plugin/standard/tasks/superagent-workspace-ui.md"))
}
tasks.check { dependsOn(verifySuperAgentWorkspaceUi) }
tasks.withType<JavaExec>().configureEach {
    dependsOn(rootProject.tasks.named("assembleWebAssets"))
    environment("REDUCTION_WEB_ASSETS", rootProject.layout.buildDirectory.dir("generated/webAssets").get().asFile.absolutePath)
}
tasks.withType<Exec>().configureEach {
    dependsOn(rootProject.tasks.named("assembleWebAssets"))
    environment("REDUCTION_WEB_ASSETS", rootProject.layout.buildDirectory.dir("generated/webAssets").get().asFile.absolutePath)
}

val modelTransportEvidence = layout.buildDirectory.dir("reports/model-transport")
val runLedgerStorageContract by tasks.registering(JavaExec::class) {
    dependsOn(tasks.testClasses)
    inputs.files(rootProject.file("docs/plugin/standard/chat/attachments.md"),
        rootProject.file("dev/checks/plugin/harness/agent-company/chat-attachments.mjs"))
    classpath = sourceSets.test.get().runtimeClasspath
    environment("REDUCTION_ROOT", rootDir.absolutePath)
    environment("REDUCTION_MODEL_TRANSPORT_EVIDENCE", modelTransportEvidence.get().asFile.absolutePath)
    mainClass.set("com.mindtravel.reduction.checks.desktopwindows.integration.RunLedgerStorageContract")
}
val runChatStreamRecoveryContract by tasks.registering(JavaExec::class) {
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.checks.desktopwindows.http.ChatStreamRecoveryContract")
}
tasks.named("check") { dependsOn(runChatStreamRecoveryContract) }
val runNativeCodexContract by tasks.registering(JavaExec::class) {
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.checks.desktopwindows.transport.NativeCodexContract")
    args(providers.gradleProperty("codexExecutable").getOrElse("codex"))
}

val cardLifecycleTraceFile = project(":plugin:standard:cards:format").layout.buildDirectory.file("card-suite/export-lifecycle-observed.json")
val observeCardExportLifecycle by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Record observations from the public CARD exporter in isolated test libraries."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.checks.desktopwindows.integration.cards.CardExportLifecycleFixtures")
    args(cardLifecycleTraceFile.get().asFile.absolutePath)
    outputs.file(cardLifecycleTraceFile)
    outputs.upToDateWhen { false } // The model check must observe this run's exporter.
}

val cardLifecycleCheck by tasks.registering(Exec::class) {
    group = "verification"
    description = "Compare the exporter's recorded actions and on-disk results to its state machine."
    dependsOn(observeCardExportLifecycle)
    workingDir(rootProject.projectDir)
    environment("CARD_LIFECYCLE_TRACES", cardLifecycleTraceFile.get().asFile.absolutePath)
    val reports = cardLifecycleTraceFile.get().asFile.parentFile
    commandLine("node", "--test", "--test-reporter=spec", "--test-reporter-destination=stdout",
        "--test-reporter=junit", "--test-reporter-destination=" + reports.resolve("export-lifecycle.xml").absolutePath,
        "plugin/standard/cards/format/test/js/export-lifecycle.test.mjs")
}

tasks.check { dependsOn(runLedgerStorageContract) }

val penAnnotationCheck by tasks.registering(JavaExec::class) {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.checks.desktopwindows.capture.PenAnnotationContract")
}
tasks.check { dependsOn(penAnnotationCheck) }

val componentOperationsTrace = project(":plugin:standard:cards:format").layout.buildDirectory.file("card-suite/component-operations-observed.json")
val observeCardComponentOperations by tasks.registering(JavaExec::class) {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.checks.desktopwindows.integration.cards.CardComponentOperationsContract")
    args(componentOperationsTrace.get().asFile.absolutePath)
    outputs.file(componentOperationsTrace)
    outputs.upToDateWhen { false }
}
val cardComponentOperationsCheck by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(observeCardComponentOperations)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/platform/desktop-common/card-component-operations.mjs", "--trace",
        componentOperationsTrace.get().asFile.absolutePath)
}
tasks.check { dependsOn(cardComponentOperationsCheck) }

val modelHarnessChiefTrace = layout.buildDirectory.file("reports/model-harness/chief.json")
val modelHarnessChiefCheck by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Exercise the production Chief through bound model sessions and strict HTTP fixtures."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.checks.desktopwindows.integration.workflow.ModelHarnessChiefContract")
    args(modelHarnessChiefTrace.get().asFile.absolutePath)
    outputs.file(modelHarnessChiefTrace)
    outputs.upToDateWhen { false }
}
tasks.check { dependsOn(modelHarnessChiefCheck) }


val modelTransportCheck by tasks.registering(Exec::class) {
    dependsOn(runLedgerStorageContract)
    environment("REDUCTION_MODEL_TRANSPORT_EVIDENCE", modelTransportEvidence.get().asFile.absolutePath)
    commandLine("node", "--test", rootProject.file("dev/checks/plugin/model/model-transport.test.mjs").absolutePath)
}
tasks.check { dependsOn(modelTransportCheck) }

val sharedModelSettingsCheck by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Verify shared model settings through actual saves, migration and encrypted two-library sync."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.checks.desktopwindows.host.SharedModelSettingsContract")
    val report = layout.buildDirectory.dir("reports/shared-model-settings")
    args(report.get().asFile.absolutePath)
    systemProperty("reduction.sharedModelSettingsChecker",
        rootProject.file("dev/checks/plugin/standard/settings/shared-model-settings.mjs").absolutePath)
    environment("DEEPSEEK_API_KEY", "shared-settings-environment-fixture")
    inputs.files(rootProject.file("docs/plugin/standard/settings/shared-model-settings.md"),
        rootProject.file("dev/checks/plugin/standard/settings/shared-model-settings.mjs"),
        rootProject.file("dev/checks/support/model/documented-machine.mjs"),
        rootProject.file("dev/checks/support/model/model.mjs"))
}
tasks.check { dependsOn(sharedModelSettingsCheck) }

val runAssistantWorkspaceReadContract by tasks.registering(JavaExec::class) {
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.checks.desktopwindows.host.tools.AssistantWorkspaceReadContract")
    args(layout.buildDirectory.file("reports/assistant-workspace-read/observed.json").get().asFile.absolutePath)
}

val assistantWorkspaceReadCheck by tasks.registering(Exec::class) {
    dependsOn(runAssistantWorkspaceReadContract)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/platform/windows/assistant-workspace-read.mjs",
        layout.buildDirectory.file("reports/assistant-workspace-read/observed.json").get().asFile.absolutePath)
}
tasks.check { dependsOn(assistantWorkspaceReadCheck) }


tasks.test {
    val workspaceCheck = rootProject.file("dev/checks/plugin/harness/opencode-workspace.mjs")
    systemProperty("reduction.opencodeWorkspaceCheck", workspaceCheck.absolutePath)
    inputs.files(workspaceCheck, rootProject.file("docs/plugin/harness/opencode.md"),
        rootProject.file("dev/checks/support/model/model.mjs"),
        rootProject.file("dev/checks/support/model/documented-machine.mjs"))
}


fun org.gradle.process.JavaForkOptions.useIsolatedProfile(temporary: File) {
    val profile = Files.createTempDirectory(temporary.toPath(), "profile-").toFile()
    for ((key, child) in mapOf("REDUCTION_CONFIG_DIR" to "config", "REDUCTION_DATA_DIR" to "data",
            "REDUCTION_TOOLS_DIR" to "tools")) {
        environment(key, profile.resolve(child).apply { mkdirs() }.absolutePath)
    }
    systemProperty("user.home", profile.resolve("home").apply { mkdirs() }.absolutePath)
}

tasks.withType<Test>().configureEach { doFirst { useIsolatedProfile(temporaryDir) } }
tasks.withType<JavaExec>().configureEach { doFirst { useIsolatedProfile(temporaryDir) } }

apply(from = "windows-native.gradle.kts")
