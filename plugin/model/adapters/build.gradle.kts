plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }

dependencies {
    implementation(project(":logging:diagnostics"))
    api(project(":runtime:api"))
    api(project(":runtime:loading"))
    api("com.squareup.okhttp3:okhttp:4.12.0")
    compileOnly("org.json:json:20240303")
}

// Fixed tests remain colocated with the production module after the source-root move.
kotlin { sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) } }
sourceSets.test { resources.srcDir("test/resources") }
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation(project(":runtime:lifecycle"))
}

val modelCleanupEvidence = layout.buildDirectory.dir("reports/model-cleanup")
tasks.test {
    systemProperty("modelCleanupEvidence", modelCleanupEvidence.get().asFile.absolutePath)
    outputs.dir(modelCleanupEvidence)
    doFirst { delete(modelCleanupEvidence) }
}

val verifyModelCleanup by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    val report = modelCleanupEvidence.get().asFile
    commandLine("node", "dev/checks/plugin/model/model-cleanup.mjs", report, report.resolve("verified.json"))
    inputs.dir(report)
    inputs.files(rootProject.file("dev/checks/plugin/model/model-cleanup.mjs"),
        rootProject.file("docs/plugin/model/model-harness-boundary.md"),
        rootProject.file("dev/checks/support/model/documented-machine.mjs"),
        rootProject.file("dev/checks/support/model/model.mjs"))
}
tasks.check { dependsOn(verifyModelCleanup) }

val bundleModelCatalog by tasks.registering(Sync::class) {
    from(rootProject.layout.projectDirectory.dir("dev/release/config")) {
        include("model-plugins.json")
        into("release")
    }
    into(layout.buildDirectory.dir("generated/releaseResources"))
}
sourceSets.main { resources.srcDir(bundleModelCatalog) }

val modelSelectionEvidence = layout.buildDirectory.dir("reports/model-selection")
tasks.test {
    val resolutionCheck = rootProject.file("dev/checks/plugin/model/model-resolution.mjs")
    val resolutionFixtures = rootProject.file("dev/checks/plugin/standard/settings/fixtures/model-resolution.json")
    systemProperty("reduction.modelResolutionCheck", resolutionCheck.absolutePath)
    systemProperty("reduction.modelResolutionFixtures", resolutionFixtures.absolutePath)
    systemProperty("reduction.modelResolutionTrace", layout.buildDirectory.file("model-resolution-trace.json").get().asFile.absolutePath)
    systemProperty("modelSelectionEvidence", modelSelectionEvidence.get().asFile.absolutePath)
    inputs.files(resolutionCheck, resolutionFixtures, rootProject.file("docs/plugin/standard/settings/model-resolution.md"),
        rootProject.file("dev/checks/support/model/model.mjs"), rootProject.file("dev/checks/support/model/documented-machine.mjs"))
    outputs.file(layout.buildDirectory.file("model-resolution-trace.json"))
    outputs.dir(modelSelectionEvidence)
    doFirst { delete(modelSelectionEvidence) }
}
val verifyModelSelection by tasks.registering(Exec::class) {
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/model/verify-model-selection.mjs",
        modelSelectionEvidence.get().asFile, modelSelectionEvidence.get().file("verified.json").asFile)
    inputs.dir(modelSelectionEvidence)
    inputs.files(rootProject.file("dev/checks/plugin/model/verify-model-selection.mjs"),
        rootProject.file("docs/plugin/model/model-selection.md"))
}
tasks.check { dependsOn(verifyModelSelection) }
