plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("storage/src", "files/src", "sync/src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }
sourceSets.test { resources.setSrcDirs(listOf("test/resources")) }

dependencies {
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
    commandLine("node", "dev/checks/data/sync/model-settings.mjs", modelSettingsEvidence.get().asFile.absolutePath)
}
tasks.check { dependsOn(verifyModelSettingsContract) }
