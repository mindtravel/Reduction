import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.LibraryElements
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins { kotlin("jvm") }

kotlin {
    jvmToolchain(17)
    sourceSets.test { kotlin.setSrcDirs(listOf("test")) }
}
sourceSets.test { resources.setSrcDirs(listOf("resources")) }

dependencies {
    testImplementation(project(":data"))
    testImplementation(project(":runtime:api"))
    testImplementation(project(":runtime:lifecycle"))
    testImplementation(project(":runtime:loading"))
    testImplementation(project(":plugin:harness:shared"))
    testImplementation(project(":plugin:harness:superagent:core"))
    testImplementation(testFixtures(project(":plugin:harness:superagent:core")))
    testImplementation(project(":plugin:harness:superagent:runtime"))
    testImplementation(project(":plugin:harness:superagent:host"))
    testImplementation(project(":plugin:standard:cards"))
    testImplementation(project(":plugin:model:support"))
    testImplementation(project(":plugin:model:deepseek"))
    testImplementation(project(":plugin:model:chatgpt"))
    testImplementation(project(":plugin:model:chatgpt-dot"))
    testImplementation("org.json:json:20240303")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    testImplementation("junit:junit:4.13.2")
}
configurations.testCompileClasspath {
    attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
}
val runtimeJar = configurations.testCompileClasspath.get().incoming.artifactView {
    componentFilter { it is ProjectComponentIdentifier && it.projectPath == ":plugin:harness:superagent:runtime" }
}.files
tasks.named<KotlinCompile>("compileTestKotlin") {
    dependsOn(runtimeJar)
    compilerOptions.freeCompilerArgs.add(provider { "-Xfriend-paths=" + runtimeJar.singleFile.absolutePath })
}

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
