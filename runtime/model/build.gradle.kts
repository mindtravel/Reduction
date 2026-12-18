plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
}

// What a model request is and how it is routed to a vendor plugin. The harness loop lives in
// runtime/chat and runtime/lifecycle; model plugins depend on this module only.
kotlin {
    jvmToolchain(17)
    compilerOptions.moduleName.set("runtime-model")
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
    sourceSets.named("testFixtures") { kotlin.setSrcDirs(listOf("testFixtures")) }
}
tasks.jar { archiveBaseName.set("runtime-model") }

dependencies {
    api(project(":runtime:api"))
    api(project(":runtime:config"))
    api(project(":runtime:http"))
    api(project(":runtime:loading"))
    implementation(project(":logging:diagnostics"))
    implementation(project(":logging:runtime-adapter"))
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
