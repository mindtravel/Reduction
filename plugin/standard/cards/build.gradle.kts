plugins {
    `java-test-fixtures`
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("testFixtures") { kotlin.setSrcDirs(listOf("testFixtures")) }
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }

dependencies {
    testFixturesImplementation(project(":data"))
    api(project(":runtime:config"))
    api(project(":runtime:api"))
    implementation(project(":runtime:lifecycle"))
    api(project(":runtime:loading"))
    api(project(":plugin:standard:cards:privacy"))
    implementation(project(":plugin:standard:cards:format"))
    api(project(":data"))
    implementation(project(":logging:diagnostics"))
    implementation(project(":logging:runtime-adapter"))

    implementation("com.google.code.gson:gson:2.10.1")
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
}

// Prompt source files are compiled centrally into PromptPack and the original workflow resource paths.
sourceSets.main { resources.exclude("prompts/**") }

val checkCardEditorWeb by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(rootProject.tasks.named("assembleWebAssets"))
    workingDir(rootProject.projectDir)
    inputs.dir("ui")
    inputs.dir(rootProject.file("dev/checks/plugin/standard/cards"))
    commandLine("node", "--test",
        "dev/checks/plugin/standard/cards/card-write-retry.test.mjs",
        "dev/checks/plugin/standard/cards/card-write-contract.test.mjs")
    doLast {
        exec {
            workingDir(rootProject.projectDir)
            commandLine("node", "dev/checks/plugin/standard/cards/card-write-contract-cases.mjs",
            "dev/checks/plugin/standard/cards/fixtures/card-write-receipts.json") }
    }
}
tasks.named("check") { dependsOn(checkCardEditorWeb) }
