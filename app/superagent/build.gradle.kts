plugins {
    kotlin("jvm")
    id("java-library")
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir(rootProject.file("tests/app/superagent")) }
}

dependencies {
    api(project(":plugin:harness:superagent:host"))
    api(project(":runtime:chat"))
    testImplementation(project(":data"))
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
}

tasks.jar { archiveBaseName.set("superagent-desktop") }

val superagentManagementEvidence = layout.buildDirectory.dir("reports/superagent-management")
tasks.test {
    systemProperty("superagentManagementEvidence", superagentManagementEvidence.get().asFile.absolutePath)
    outputs.dir(superagentManagementEvidence)
    doFirst { delete(superagentManagementEvidence) }
}

val verifyWorkspaceManagement by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/harness/superagent/verify-workspace-management.mjs",
        superagentManagementEvidence.get().asFile, layout.buildDirectory.file("reports/superagent-management-verified.json").get().asFile)
}
tasks.check { dependsOn(verifyWorkspaceManagement) }
