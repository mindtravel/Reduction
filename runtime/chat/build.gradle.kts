plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(17)
    compilerOptions.moduleName.set("runtime-chat")
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
    sourceSets.named("testFixtures") { kotlin.setSrcDirs(listOf("testFixtures")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }
tasks.jar { archiveBaseName.set("runtime-chat") }

dependencies {
    api(project(":runtime:api"))
    implementation(files(rootProject.file("dev/build/vendor/markdown/commonmark-0.24.0.jar")))
    api(project(":runtime:lifecycle"))
    api(project(":runtime:loading"))
    api(project(":runtime:tool"))
    api(project(":runtime:model"))
    implementation(project(":logging:diagnostics"))
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation(testFixtures(project(":runtime:model")))
}
