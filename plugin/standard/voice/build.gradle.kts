plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    // The Doubao loopback server is shared with the desktop host's capture tests.
    sourceSets.named("testFixtures") { kotlin.setSrcDirs(listOf("testFixtures")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources/android/raw", "resources/plugin")) }
// Keep the cue-containing distribution artifact identity while the module follows its owner path.
base { archivesName.set("media") }

dependencies {
    implementation(project(":logging:diagnostics"))
    implementation(project(":logging:runtime-adapter"))
    api(project(":runtime:config"))
    api(project(":runtime:api"))
    api(project(":runtime:http"))
    api(project(":runtime:loading"))
    implementation(project(":data"))
    implementation(project(":logging:audit"))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
}

// Fixed tests remain colocated with the production module after the source-root move.
kotlin { sourceSets.named("test") {
    kotlin.setSrcDirs(listOf("test"))
} }
sourceSets.test { resources.srcDir("test/resources") }
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testFixturesImplementation("org.json:json:20240303")
}
tasks.test {
    inputs.files(
        rootProject.file("docs/plugin/harness/agent-company/superagent-conversation-delivery.md"),
        rootProject.file("dev/checks/plugin/standard/voice/task-result-speech.mjs")
    )
}
