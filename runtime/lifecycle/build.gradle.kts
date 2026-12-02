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
sourceSets.test { resources.setSrcDirs(listOf("test/resources")) }

dependencies {
    api(project(":runtime:api"))
    compileOnly("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

val modelSelectionEvidence = layout.buildDirectory.dir("reports/model-selection")
tasks.test {
    systemProperty("modelSelectionEvidence", modelSelectionEvidence.get().asFile.absolutePath)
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
