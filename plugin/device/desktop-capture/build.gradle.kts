plugins {
    kotlin("jvm")
    `java-library`
}

// Capture on a desktop: microphone and system audio, window pictures, pen annotations and the
// realtime voice device. The host supplies the platform's processes and browser.
kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
}

dependencies {
    api(project(":runtime:api"))
    api(project(":runtime:platform"))
    api(project(":runtime:loading"))
    api(project(":plugin:standard:voice"))
    implementation(project(":logging:diagnostics"))
    implementation(project(":logging:runtime-adapter"))
    implementation("org.json:json:20240303")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
tasks.jar { archiveBaseName.set("desktop-capture") }
