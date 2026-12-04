plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }

dependencies {
    api(project(":runtime:api"))
    api(project(":runtime:model"))
    api(project(":plugin:model:support"))
    api("com.squareup.okhttp3:okhttp:4.12.0")

    compileOnly("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
    // Tests drive real turns through the chat session; production code depends on runtime/model only.
    testImplementation(project(":runtime:chat"))
    testImplementation("org.json:json:20240303")
    testImplementation(project(":logging:runtime-adapter"))
    testImplementation(project(":logging:diagnostics"))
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
