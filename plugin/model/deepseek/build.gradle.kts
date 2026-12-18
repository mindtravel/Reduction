plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }

dependencies {
    api(project(":runtime:api"))
    api(project(":runtime:model"))
    api(project(":plugin:model:support"))
    implementation(project(":logging:diagnostics"))
    api("com.squareup.okhttp3:okhttp:4.12.0")
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
    testImplementation("junit:junit:4.13.2")
    // Tests drive real turns through the chat session; production code depends on runtime/model only.
    testImplementation(project(":runtime:chat"))
    testImplementation(testFixtures(project(":runtime:model")))
    testImplementation(testFixtures(project(":runtime:chat")))
    testImplementation("org.json:json:20240303")

}

