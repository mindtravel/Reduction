plugins {
    kotlin("jvm")
    `java-library`
}

// Shared by the model plugins: the bound session base and the Responses wire. A library, not a plugin.
kotlin {
    jvmToolchain(17)
    compilerOptions.moduleName.set("model-support")
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
}

dependencies {
    api(project(":runtime:api"))
    api(project(":runtime:http"))
    api(project(":runtime:model"))
    implementation(project(":logging:diagnostics"))
    compileOnly("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
    // Tests drive real turns through the chat session; production code depends on runtime/model only.
    testImplementation(project(":runtime:chat"))
    testImplementation(testFixtures(project(":runtime:model")))
    testImplementation(testFixtures(project(":runtime:chat")))
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation(project(":logging:runtime-adapter"))
}
tasks.jar { archiveBaseName.set("model-support") }

val modalityEvidence = layout.buildDirectory.file("codex-modalities.json")
val sessionEvidence = layout.buildDirectory.file("codex-session.json")
val benchmarkEvidence = layout.buildDirectory.file("codex-session-benchmark.json")
tasks.test { outputs.file(modalityEvidence); outputs.file(sessionEvidence); outputs.file(benchmarkEvidence) }
val verifyModalities by tasks.registering(Exec::class) {
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node","dev/checks/plugin/model/support/modalities.mjs",modalityEvidence.get().asFile)
}
val verifyCodexSession by tasks.registering(Exec::class) {
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node","dev/checks/plugin/model/support/codex-session.mjs",sessionEvidence.get().asFile,benchmarkEvidence.get().asFile)
}
tasks.check { dependsOn(verifyModalities, verifyCodexSession) }
