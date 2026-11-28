plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }

dependencies {
    api(project(":plugin:standard:settings"))
    api(project(":runtime:assembly"))
    api(project(":runtime:api"))
    api(project(":runtime:lifecycle"))
    api(project(":runtime:loading"))
    api(project(":runtime:permissions"))
    api(project(":runtime:privacy"))
    api(project(":plugin:standard:cards:format"))
    api(project(":data"))
    api(project(":logging:audit"))

    implementation("com.google.code.gson:gson:2.10.1")
    compileOnly("org.json:json:20240303")
    compileOnly("androidx.annotation:annotation-jvm:1.8.1")
}

// Prompt source files are compiled centrally into PromptPack and the original workflow resource paths.
sourceSets.main { resources.exclude("prompts/**") }

val checkCardWriteContract by tasks.registering(Exec::class) {
    group = "verification"
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/build/generate-card-write-contract.mjs", "--check")
    inputs.files(
        rootProject.file("plugin/standard/cards/contracts/card-write-contract.json"),
        rootProject.file("dev/build/generate-card-write-contract.mjs"),
        file("ui/card-write-contract.js"), file("src/CardWriteContract.kt")
    )
}
tasks.named("compileKotlin") { dependsOn(checkCardWriteContract) }
rootProject.tasks.named("assembleWebAssets") { dependsOn(checkCardWriteContract) }

val checkCardEditorWeb by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(checkCardWriteContract, rootProject.tasks.named("assembleWebAssets"))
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
tasks.named("test") { dependsOn(checkCardEditorWeb) }
tasks.named("check") { dependsOn(checkCardEditorWeb) }
