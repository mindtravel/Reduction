import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.LibraryElements
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

// Host services assemble the current feature contracts from their new source owners.
plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

sourceSets.main {
    resources {
        setSrcDirs(listOf("resources"))
    }
}

dependencies {
    implementation(project(":runtime:api"))
    implementation(project(":runtime:assembly"))
    implementation(project(":runtime:lifecycle"))
    implementation(project(":runtime:loading"))
    implementation(project(":runtime:permissions"))
    implementation(project(":runtime:privacy"))
    implementation(project(":data"))
    implementation(project(":logging"))
    implementation(project(":plugin:standard:chat"))
    implementation(project(":plugin:standard:agent-company"))
    implementation(project(":plugin:standard:cards"))
    implementation(project(":plugin:standard:tasks"))
    implementation(project(":plugin:standard:voice"))
    implementation(project(":plugin:standard:settings"))
    implementation(project(":plugin:model:adapters"))
    implementation(project(":plugin:standard:ui"))
    implementation(project(":plugin:harness:agent-company:jvm"))
    implementation(project(":plugin:harness:opencode"))
    runtimeOnly(project(":plugin:device:mika"))
    compileOnly("androidx.annotation:annotation-jvm:1.8.1")
    implementation("org.xerial:sqlite-jdbc:3.46.1.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.json:json:20240303")
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    implementation("com.google.code.gson:gson:2.10.1")
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test", rootProject.file("tests/platform/windows"))) }
}
sourceSets.test { resources.setSrcDirs(listOf("test/resources")) }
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

tasks.register<JavaExec>("runSuperAgentLiveDelegation") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.mindtravel.reduction.desktop.SuperAgentDesktopEntryTest\$LiveDelegation")
    doFirst { args(providers.gradleProperty("superAgentLiveDirectory").get()) }
}

tasks.register<JavaExec>("runSuperAgentDeepSeekConcurrency") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.mindtravel.reduction.desktop.SuperAgentDesktopEntryTest\$LiveDelegation")
    val report = layout.buildDirectory.file("reports/superagent-deepseek-concurrency/live-result.json")
    doFirst {
        delete(report.get().asFile)
        check(!System.getenv("DEEPSEEK_API_KEY").isNullOrBlank()) {
            "Set DEEPSEEK_API_KEY in the release environment to run the real concurrency test."
        }
        args("--deepseek", report.get().asFile.absolutePath)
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
tasks.jar { archiveBaseName.set("desktop") }

// Existing host tests retain friend access without broadening production APIs.
configurations.named("testCompileClasspath") {
    attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
}
val productionJars = configurations.named("testCompileClasspath").get().incoming.artifactView {
    componentFilter { it is ProjectComponentIdentifier }
}.files
val mainClasses = sourceSets.main.get().output.classesDirs
tasks.named<KotlinCompile>("compileTestKotlin") {
    dependsOn(productionJars, mainClasses)
    compilerOptions.freeCompilerArgs.add(provider {
        "-Xfriend-paths=" + (productionJars.files + mainClasses.files).sortedBy { it.absolutePath }.joinToString(",") { it.absolutePath }
    })
}
tasks.withType<JavaExec>().configureEach {
    dependsOn(rootProject.tasks.named("assembleWebAssets"))
    environment("REDUCTION_WEB_ASSETS", rootProject.layout.buildDirectory.dir("generated/webAssets").get().asFile.absolutePath)
}
tasks.withType<Exec>().configureEach {
    dependsOn(rootProject.tasks.named("assembleWebAssets"))
    environment("REDUCTION_WEB_ASSETS", rootProject.layout.buildDirectory.dir("generated/webAssets").get().asFile.absolutePath)
}

application {
    mainClass.set("com.mindtravel.reduction.desktop.MainKt")
    applicationName = "reduction"
    // A plain IPv4 listener: the only kind Windows forwards "localhost" to when this runs inside WSL.
    applicationDefaultJvmArgs = listOf("-Djava.net.preferIPv4Stack=true")
}

val modelTransportEvidence = layout.buildDirectory.dir("reports/model-transport")
val runLedgerStorageContract by tasks.registering(JavaExec::class) {
    dependsOn(tasks.testClasses)
    inputs.files(rootProject.file("docs/plugin/standard/chat/attachments.md"),
        rootProject.file("dev/checks/plugin/harness/agent-company/chat-attachments.mjs"))
    classpath = sourceSets.test.get().runtimeClasspath
    environment("REDUCTION_ROOT", rootDir.absolutePath)
    environment("REDUCTION_MODEL_TRANSPORT_EVIDENCE", modelTransportEvidence.get().asFile.absolutePath)
    mainClass.set("com.mindtravel.reduction.desktop.RunLedgerStorageContract")
}
val runChatStreamRecoveryContract by tasks.registering(JavaExec::class) {
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.desktop.ChatStreamRecoveryContract")
}
tasks.named("check") { dependsOn(runChatStreamRecoveryContract) }
val runNativeCodexContract by tasks.registering(JavaExec::class) {
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.desktop.NativeCodexContract")
    args(providers.gradleProperty("codexExecutable").getOrElse("codex"))
}

val cardLifecycleTraceFile = project(":plugin:standard:cards:format").layout.buildDirectory.file("card-suite/export-lifecycle-observed.json")
val observeCardExportLifecycle by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Record observations from the public CARD exporter in isolated test libraries."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.desktop.CardExportLifecycleFixtures")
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

tasks.processResources {
    from(rootProject.tasks.named("writeTraceVersion"))
    filePermissions { unix("rw-r--r--") }
    from(rootProject.tasks.named("buildReleaseSkins"))
    from(rootProject.tasks.named("buildDocumentCatalog"))
}
// The development launcher reads all installed skins before the distribution resources.
tasks.named<JavaExec>("run") {
    environment("REDUCTION_ROOT", providers.environmentVariable("REDUCTION_ROOT").getOrElse(rootDir.absolutePath))
    classpath = files(rootProject.tasks.named("buildSkins")) + classpath
}
tasks.check { dependsOn(runLedgerStorageContract) }

val penAnnotationCheck by tasks.registering(JavaExec::class) {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.desktop.PenAnnotationContract")
}
tasks.check { dependsOn(penAnnotationCheck) }

val componentOperationsTrace = project(":plugin:standard:cards:format").layout.buildDirectory.file("card-suite/component-operations-observed.json")
val observeCardComponentOperations by tasks.registering(JavaExec::class) {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.desktop.CardComponentOperationsContract")
    args(componentOperationsTrace.get().asFile.absolutePath)
    outputs.file(componentOperationsTrace)
    outputs.upToDateWhen { false }
}
val cardComponentOperationsCheck by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(observeCardComponentOperations)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/platform/windows/card-component-operations.mjs", "--trace",
        componentOperationsTrace.get().asFile.absolutePath)
}
tasks.check { dependsOn(cardComponentOperationsCheck) }

val modelHarnessChiefTrace = layout.buildDirectory.file("reports/model-harness/chief.json")
val modelHarnessChiefCheck by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Exercise the production Chief through bound model sessions and strict HTTP fixtures."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.desktop.ModelHarnessChiefContract")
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
    mainClass.set("com.mindtravel.reduction.desktop.SharedModelSettingsContract")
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
    mainClass.set("com.mindtravel.reduction.desktop.AssistantWorkspaceReadContract")
    args(layout.buildDirectory.file("reports/assistant-workspace-read/observed.json").get().asFile.absolutePath)
}

val assistantWorkspaceReadCheck by tasks.registering(Exec::class) {
    dependsOn(runAssistantWorkspaceReadContract)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/platform/windows/assistant-workspace-read.mjs",
        layout.buildDirectory.file("reports/assistant-workspace-read/observed.json").get().asFile.absolutePath)
}
tasks.check { dependsOn(assistantWorkspaceReadCheck) }

val desktopStartupPerformance by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn("installDist","testClasses",":plugin:standard:cards:format:prepareCardBrowserDependencies")
    workingDir(rootProject.projectDir)
    commandLine("node","tests/platform/windows/startup/performance.mjs")
}
tasks.check { dependsOn(desktopStartupPerformance) }
