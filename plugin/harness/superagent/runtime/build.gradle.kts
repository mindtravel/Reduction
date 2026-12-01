plugins {
    kotlin("jvm")
    id("java-library")
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir(rootProject.file("tests/plugin/harness/superagent/runtime/test")) }
}
sourceSets.main { resources.srcDir("resources") }
sourceSets.test { resources.srcDir(rootProject.file("tests/plugin/harness/superagent/runtime/resources")) }

dependencies {
    api(project(":plugin:harness:superagent:core"))
    api(project(":runtime:api"))
    api(project(":runtime:lifecycle"))
    api(project(":data"))
    implementation("com.ibm.icu:icu4j:78.3")
    testImplementation(project(":plugin:harness:superagent:adapter"))
    testImplementation(project(":plugin:model:adapters"))
    testImplementation(testFixtures(project(":plugin:harness:superagent:core")))
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    testImplementation("junit:junit:4.13.2")
}

tasks.jar { archiveBaseName.set("superagent-runtime") }

val runtimeServicesEvidence = layout.buildDirectory.dir("reports/superagent-runtime-services")
val nativeSessionEvidence = layout.buildDirectory.dir("reports/superagent-native-sessions")
val workspaceRuntimeEvidence = layout.buildDirectory.dir("reports/superagent-workspace-runtime")
val managementApiEvidence = layout.buildDirectory.dir("reports/superagent-management-api")
tasks.test {
    systemProperty("runtimeServicesEvidence", runtimeServicesEvidence.get().asFile.absolutePath)
    systemProperty("nativeSessionEvidence", nativeSessionEvidence.get().asFile.absolutePath)
    systemProperty("workspaceRuntimeEvidence", workspaceRuntimeEvidence.get().asFile.absolutePath)
    systemProperty("superagent.management.evidence", managementApiEvidence.get().asFile.absolutePath)
    outputs.dirs(runtimeServicesEvidence, nativeSessionEvidence, workspaceRuntimeEvidence, managementApiEvidence)
    doFirst { delete(runtimeServicesEvidence, nativeSessionEvidence, workspaceRuntimeEvidence, managementApiEvidence) }
}

val verifyNativeSessions by tasks.registering(Exec::class) {
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/harness/superagent/verify-native-sessions.mjs",
        nativeSessionEvidence.get().asFile, nativeSessionEvidence.get().file("verified.json").asFile)
}
val verifyWorkspaceRuntimeShutdown by tasks.registering(Exec::class) {
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/harness/superagent/verify-runtime-shutdown.mjs",
        workspaceRuntimeEvidence.get().asFile, workspaceRuntimeEvidence.get().file("verified.json").asFile)
}
val verifyManagementApi by tasks.registering(Exec::class) {
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    val evidence = managementApiEvidence.get().asFile
    commandLine("node", "dev/checks/plugin/harness/superagent/verify-management-api.mjs",
        evidence, layout.buildDirectory.file("reports/superagent-management-api-verified.json").get().asFile)
}
tasks.check { dependsOn(verifyNativeSessions, verifyWorkspaceRuntimeShutdown, verifyManagementApi) }
