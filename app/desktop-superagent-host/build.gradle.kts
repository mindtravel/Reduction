plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
}

sourceSets.main {
    kotlin.setSrcDirs(listOf("src"))
    resources.setSrcDirs(listOf("resources"))
}

sourceSets.test { kotlin.setSrcDirs(listOf("test")) }

dependencies {
    api(project(":runtime:platform"))
    api(project(":app:desktop-common"))
    implementation(project(":platform:desktop-common"))
    implementation(project(":logging:runtime-adapter"))
    testImplementation("junit:junit:4.13.2")
    testImplementation(project(":plugin:standard:tasks"))
    testImplementation(testFixtures(project(":runtime:api")))
    testImplementation(testFixtures(project(":runtime:config")))
    testImplementation(testFixtures(project(":runtime:platform")))
    testImplementation(testFixtures(project(":runtime:chat")))
    testImplementation(testFixtures(project(":runtime:model")))
    testImplementation(testFixtures(project(":runtime:loading")))
    testImplementation(testFixtures(project(":app:desktop-common")))
    testRuntimeOnly(project(":plugin:model:deepseek"))
    testImplementation(project(":plugin:model:codex"))
    testImplementation(testFixtures(project(":plugin:model:codex")))
    implementation(project(":runtime:api"))
    implementation(project(":runtime:chat"))
    implementation(project(":runtime:config"))
    implementation(project(":runtime:http"))
    implementation(project(":runtime:lifecycle"))
    implementation(project(":runtime:loading"))
    implementation(project(":runtime:model"))
    implementation(project(":runtime:permissions"))
    implementation(project(":runtime:tool"))
    implementation(project(":runtime:workspace"))
    implementation(project(":data"))
    implementation(project(":logging:diagnostics"))
    implementation(project(":logging:audit"))
    implementation(project(":plugin:harness:shared"))
    implementation(project(":plugin:harness:superagent:core"))
    implementation(project(":plugin:harness:superagent:runtime"))
    implementation(project(":plugin:model:support"))
    implementation(project(":plugin:skill"))
    implementation(project(":plugin:standard:cards"))
    implementation(project(":plugin:standard:cards:format"))
    implementation(project(":plugin:standard:cards:privacy"))
    implementation(project(":plugin:standard:cards:tools"))
    implementation(project(":plugin:standard:chat"))
    implementation(project(":plugin:standard:settings"))
    implementation(project(":plugin:tool:search"))
    implementation(project(":plugin:tool:workspace"))
    implementation(project(":plugin:tool:support"))
    compileOnly("androidx.annotation:annotation-jvm:1.8.1")
    implementation("org.xerial:sqlite-jdbc:3.46.1.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.json:json:20240303")
}

kotlin {
    jvmToolchain(17)
}

val codexSubscriptionTrace = layout.buildDirectory.file("codex-subscription.json")
val codexRolesTrace = layout.buildDirectory.file("codex-roles.json")
tasks.test {
    dependsOn(":plugin:standard:cards:format:prepareCardBrowserDependencies")
    inputs.files(rootProject.file("dev/checks/app/desktop-superagent-host/card-concurrent-edit.mjs"),
        rootProject.file("dev/checks/app/desktop-superagent-host/card-version-contract.mjs"),
        rootProject.file("docs/plugin/standard/cards/card-page-mode.md"),
        rootProject.file("dev/checks/support/browser/playwright-fixture.mjs"),
        rootProject.file("dev/checks/support/browser/preview-server.mjs"))
    environment("REDUCTION_CODEX_TRACE", codexSubscriptionTrace.get().asFile.absolutePath)
    environment("REDUCTION_CODEX_ROLE_TRACE", codexRolesTrace.get().asFile.absolutePath)
    doFirst { codexSubscriptionTrace.get().asFile.delete(); codexRolesTrace.get().asFile.delete() }
}
val verifyCodexChoice by tasks.registering(Exec::class) {
    group = "verification"; dependsOn(tasks.test); workingDir(rootProject.projectDir)
    commandLine("node", rootProject.file("dev/checks/app/desktop-superagent-host/codex-choice.mjs"))
}
val verifyCodexSubscription by tasks.registering(Exec::class) {
    group = "verification"; dependsOn(tasks.test); workingDir(rootProject.projectDir)
    commandLine("node", rootProject.file("dev/checks/app/desktop-superagent-host/codex-subscription.mjs"), codexSubscriptionTrace.get().asFile.absolutePath)
}
val verifyCodexRoles by tasks.registering(Exec::class) {
    group = "verification"; dependsOn(tasks.test); workingDir(rootProject.projectDir)
    commandLine("node", rootProject.file("dev/checks/app/desktop-superagent-host/codex-roles.mjs"), codexRolesTrace.get().asFile.absolutePath)
}
val verifyToolPreparation by tasks.registering(Exec::class) {
    group = "verification"; dependsOn(tasks.test); workingDir(rootProject.projectDir)
    commandLine("node", rootProject.file("dev/checks/app/desktop-superagent-host/tool-preparation.mjs"))
}
tasks.named("check") { dependsOn(verifyCodexChoice, verifyCodexSubscription, verifyCodexRoles, verifyToolPreparation) }

tasks.processResources {
    filePermissions { unix("rw-r--r--") }
}

tasks.jar { archiveBaseName.set("desktop-superagent-host") }
