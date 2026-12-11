import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.LibraryElements
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins { kotlin("jvm") }

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(emptyList<String>()) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test/kotlin")) }
}
sourceSets.main { resources.setSrcDirs(emptyList<String>()) }
sourceSets.test {
    resources.setSrcDirs(listOf("test/resources"))
    resources.srcDir(rootProject.tasks.named("assembleWebAssets"))
}

val productionModules = listOf(
    ":runtime:api", ":runtime:lifecycle", ":runtime:loading", ":runtime:permissions", ":plugin:standard:cards:privacy",
    ":data", ":logging:diagnostics", ":logging:audit",
    ":plugin:standard:cards:format", ":plugin:standard:cards", ":plugin:standard:chat",
    ":plugin:standard:tasks", ":plugin:standard:voice", ":plugin:standard:settings",
    ":plugin:model:support", ":plugin:model:deepseek", ":plugin:model:completions",
    ":plugin:tool:calculator", ":plugin:tool:search", ":plugin:tool:article",
    ":plugin:tool:github", ":plugin:tool:zhihu",
    ":plugin:device:mika", ":plugin:device:tailscale",
    ":plugin:harness:shared", ":plugin:skill"
)
dependencies {
    testImplementation(project(":logging:runtime-adapter"))
    productionModules.forEach { testImplementation(project(it)) }
    testImplementation(project(":app:desktop-host"))
    testImplementation(testFixtures(project(":runtime:api")))
    testImplementation(testFixtures(project(":runtime:config")))
    testImplementation(testFixtures(project(":runtime:chat")))
    testImplementation(testFixtures(project(":runtime:model")))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
}

// Existing cross-module tests retain access to their former application's internal APIs.
configurations.named("testCompileClasspath") {
    attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
}
val productionJars = configurations.named("testCompileClasspath").get().incoming.artifactView {
    componentFilter { it is ProjectComponentIdentifier }
}.files
tasks.named<KotlinCompile>("compileTestKotlin") {
    dependsOn(productionJars)
    compilerOptions.freeCompilerArgs.add(provider {
        "-Xfriend-paths=" + productionJars.files.sortedBy { it.absolutePath }.joinToString(",") { it.absolutePath }
    })
}
tasks.processTestResources { filePermissions { unix("rw-r--r--") } }
tasks.test {
    // The attachment boundary test builds a wire string too large for the default 512 MiB worker heap.
    maxHeapSize = "1536m"
    dependsOn(":plugin:standard:cards:format:prepareCardBrowserDependencies")
    dependsOn(rootProject.tasks.named("assembleWebAssets"))
    systemProperty("reduction.webAssets", rootProject.layout.buildDirectory.dir("generated/webAssets").get().asFile.absolutePath)
    val roundCheck = rootProject.file("dev/checks/integration/application/assistant-card-round.mjs")
    inputs.files(roundCheck, rootProject.file("dev/checks/support/model/model.mjs"),
        rootProject.file("dev/checks/support/model/documented-machine.mjs"), rootProject.file("docs/plugin/harness/harness-loop-contract.md"))
    inputs.files(rootProject.file("docs/plugin/harness/model-harness-protocol.md"))
    inputs.files(rootProject.file("dev/checks/integration/application/card-lookup.mjs"),
        rootProject.file("docs/plugin/standard/cards/card-lookup.md"))
    inputs.files(rootProject.file("dev/checks/integration/application/card-export-commit.mjs"),
        rootProject.file("plugin/standard/cards/format/export-commit.md"), rootProject.file("dev/checks/integration/card-copy-native.mjs"),
        rootProject.file("docs/plugin/standard/cards/format/copy-selection.md"))
    inputs.file(rootProject.file("plugin/standard/cards/format/test/resources/com/mindtravel/reduction/plugin/standard/cards/format/resource-address-cases.json"))
    inputs.files(rootProject.file("docs/plugin/model/model-harness-boundary.md"),
        rootProject.file("dev/checks/plugin/model/model-combinations.mjs"))
    outputs.file(layout.buildDirectory.file("reports/model-combinations/observed.json"))
}

// Offline adapter/shared-loop observations. The legacy Chief production observation was
// archived with that harness, so it is not part of this check; SuperAgent session evidence
// comes from the desktop Windows suite (verifySuperAgentDesktopEntry) and live DeepSeek
// acceptance from release prepare (runSuperAgentDeepSeekConcurrency).
val modelHarnessCombinationCheck by tasks.registering(Exec::class) {
    group = "verification"
    description = "Check actual adapter/Harness wire observations against the model and session state machines."
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/model/model-combinations.mjs", "--observed",
        layout.buildDirectory.file("reports/model-combinations/observed.json").get().asFile.absolutePath)
}

tasks.test {
    val cardSession = rootProject.file("dev/checks/integration/application/card-editor-session-host.mjs")
    val cardReceipts = rootProject.file("dev/checks/plugin/standard/cards/fixtures/card-write-receipts.json")
    val cardReceiptCheck = rootProject.file("dev/checks/plugin/standard/cards/card-write-contract-cases.mjs")
    systemProperty("reduction.cardWriteReceiptFixtures", cardReceipts.absolutePath)
    systemProperty("reduction.cardWriteReceiptCheck", cardReceiptCheck.absolutePath)
    inputs.files(cardSession, cardReceipts, cardReceiptCheck,
        rootProject.file("docs/data/storage/card-management.md"))
}
