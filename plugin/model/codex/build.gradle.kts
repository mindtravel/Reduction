plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
    sourceSets.named("testFixtures") { kotlin.setSrcDirs(listOf("testFixtures")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }
sourceSets.testFixtures { resources.setSrcDirs(listOf("testFixtures/resources")) }

dependencies {
    api(project(":runtime:api"))
    api(project(":runtime:model"))
    api(project(":plugin:model:support"))
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
    testImplementation("junit:junit:4.13.2")
    testImplementation(project(":runtime:lifecycle"))
    testImplementation("org.json:json:20240303")
    testFixturesImplementation("org.json:json:20240303")
}

val modalityEvidence = layout.buildDirectory.file("codex-modalities.json")
val sessionEvidence = layout.buildDirectory.file("codex-session.json")
val benchmarkEvidence = layout.buildDirectory.file("codex-session-benchmark.json")
tasks.test { outputs.file(modalityEvidence); outputs.file(sessionEvidence); outputs.file(benchmarkEvidence) }
val verifyModalities by tasks.registering(Exec::class) {
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node","dev/checks/plugin/model/codex/modalities.mjs",modalityEvidence.get().asFile)
}
val verifyCodexSession by tasks.registering(Exec::class) {
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node","dev/checks/plugin/model/codex/codex-session.mjs",sessionEvidence.get().asFile,benchmarkEvidence.get().asFile)
}
tasks.check { dependsOn(verifyModalities, verifyCodexSession) }
