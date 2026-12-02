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
    testImplementation(project(":logging:runtime-adapter"))
    testImplementation(project(":logging:diagnostics"))
    api(project(":runtime:api"))
    api(project(":runtime:http"))
    api(project(":plugin:model:support"))
    api("com.squareup.okhttp3:okhttp:4.12.0")
    compileOnly("org.json:json:20240303")
}

// Fixed tests remain colocated with the production module after the source-root move.
kotlin { sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) } }
sourceSets.test { resources.srcDir("test/resources") }
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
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

tasks.test {
    val resolutionCheck = rootProject.file("dev/checks/plugin/model/model-resolution.mjs")
    val resolutionFixtures = rootProject.file("dev/checks/plugin/standard/settings/fixtures/model-resolution.json")
    systemProperty("reduction.modelResolutionCheck", resolutionCheck.absolutePath)
    systemProperty("reduction.modelResolutionFixtures", resolutionFixtures.absolutePath)
    systemProperty("reduction.modelResolutionTrace", layout.buildDirectory.file("model-resolution-trace.json").get().asFile.absolutePath)
    inputs.files(resolutionCheck, resolutionFixtures, rootProject.file("docs/plugin/standard/settings/model-resolution.md"),
        rootProject.file("dev/checks/support/model/model.mjs"), rootProject.file("dev/checks/support/model/documented-machine.mjs"))
    outputs.file(layout.buildDirectory.file("model-resolution-trace.json"))
}
