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
sourceSets.test { resources.setSrcDirs(listOf("test/resources")) }

dependencies {
    api(project(":runtime:api"))
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    testImplementation("junit:junit:4.13.2")
}

tasks.test { maxHeapSize = "256m" }

val modelSettingsEvidence = layout.buildDirectory.dir("model-settings-evidence")
tasks.test {
    systemProperty("modelSettingsEvidence", modelSettingsEvidence.get().asFile.absolutePath)
    outputs.dir(modelSettingsEvidence)
    doFirst { delete(modelSettingsEvidence) }
}
val verifyModelSettingsContract by tasks.registering(Exec::class) {
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/data/src/sync/model-settings.mjs", modelSettingsEvidence.get().asFile.absolutePath)
}
tasks.check { dependsOn(verifyModelSettingsContract) }

val sqliteCloseEvidence = layout.buildDirectory.dir("reports/sqlite-close")
tasks.test {
    systemProperty("sqliteCloseEvidence", sqliteCloseEvidence.get().asFile.absolutePath)
    outputs.dir(sqliteCloseEvidence)
    doFirst { delete(sqliteCloseEvidence) }
}
val verifySqliteClose by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/data/src/storage/sqlite/verify-state-traces.mjs", "--close-traces",
        sqliteCloseEvidence.get().asFile, sqliteCloseEvidence.get().file("verified.json").asFile)
    inputs.dir(sqliteCloseEvidence)
    inputs.files(rootProject.file("dev/checks/data/src/storage/sqlite/verify-state-traces.mjs"),
        rootProject.file("docs/data/storage/sqlite-interface.md"),
        rootProject.file("dev/checks/support/model/documented-machine.mjs"),
        rootProject.file("dev/checks/support/model/model.mjs"))
}
tasks.check { dependsOn(verifySqliteClose) }
