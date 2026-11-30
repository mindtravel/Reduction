plugins {
    kotlin("jvm")
    id("java-library")
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir("test") }
}
sourceSets.main { resources.srcDir("resources") }

dependencies {
    api(project(":plugin:standard:settings"))
    api(project(":runtime:api"))
    api(project(":runtime:loading"))
    api(project(":runtime:permissions"))
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    val workspaceCheck = rootProject.file("dev/checks/plugin/harness/opencode-workspace.mjs")
    systemProperty("reduction.opencodeWorkspaceCheck", workspaceCheck.absolutePath)
    inputs.files(workspaceCheck, rootProject.file("docs/plugin/harness/opencode.md"),
        rootProject.file("dev/checks/support/model/model.mjs"),
        rootProject.file("dev/checks/support/model/documented-machine.mjs"))
}

tasks.jar { archiveBaseName.set("opencode") }
