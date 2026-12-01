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
    api(project(":plugin:standard:cards"))
    api(project(":plugin:standard:tasks"))
    api(project(":plugin:standard:voice"))
    api(project(":plugin:model:adapters"))
    api(project(":plugin:skill"))
    api(project(":logging:audit"))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    compileOnly("org.json:json:20240303")
    compileOnly("androidx.annotation:annotation-jvm:1.8.1")
}

// Prompt source files are compiled centrally into PromptPack and the original workflow resource paths.
sourceSets.main { resources.exclude("prompts/**") }

// Fixed tests remain colocated with the production module after the source-root move.
kotlin { sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) } }
sourceSets.test { resources.srcDir("test/resources") }
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
}

val workspaceReceiptEvidence = layout.buildDirectory.dir("reports/workspace-delivery-receipts")
tasks.test {
    systemProperty("workspaceReceiptEvidence", workspaceReceiptEvidence.get().asFile.absolutePath)
    outputs.dir(workspaceReceiptEvidence)
    doFirst { delete(workspaceReceiptEvidence) }
}
