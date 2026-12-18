plugins {
    kotlin("jvm")
    `java-library`
}

// Shared by the model plugins: the bound session base and the Responses wire. A library, not a plugin.
kotlin {
    jvmToolchain(17)
    compilerOptions.moduleName.set("model-support")
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
}

dependencies {
    api(project(":runtime:api"))
    api(project(":runtime:http"))
    api(project(":runtime:model"))
    implementation(project(":logging:diagnostics"))
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
    testImplementation("junit:junit:4.13.2")
    // Tests drive real turns through the chat session; production code depends on runtime/model only.
    testImplementation(project(":runtime:chat"))
    testImplementation(testFixtures(project(":runtime:model")))
    testImplementation(testFixtures(project(":runtime:chat")))
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation(project(":logging:runtime-adapter"))
}
tasks.jar { archiveBaseName.set("model-support") }
