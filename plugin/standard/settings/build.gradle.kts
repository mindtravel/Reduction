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
    api(project(":runtime:loading"))
    api(project(":runtime:permissions"))
    api(project(":data"))
    api("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    compileOnly("org.json:json:20240303")
    compileOnly("androidx.annotation:annotation-jvm:1.8.1")
}


val bundleReleaseDefaults by tasks.registering(Sync::class) {
    from(rootProject.layout.projectDirectory.dir("dev/release/config")) {
        include("settings.json")
        into("release")
    }
    into(layout.buildDirectory.dir("generated/releaseResources"))
}
sourceSets.main { resources.srcDir(bundleReleaseDefaults) }
tasks.test {
    val resolutionCheck = rootProject.file("dev/checks/plugin/standard/settings/model-resolution.mjs")
    val resolutionFixtures = rootProject.file("dev/checks/plugin/standard/settings/fixtures/model-resolution.json")
    systemProperty("reduction.modelResolutionCheck", resolutionCheck.absolutePath)
    systemProperty("reduction.modelResolutionFixtures", resolutionFixtures.absolutePath)
    systemProperty("reduction.modelResolutionTrace", layout.buildDirectory.file("model-resolution-trace.json").get().asFile.absolutePath)
    inputs.files(resolutionCheck, resolutionFixtures, rootProject.file("docs/plugin/standard/settings/model-resolution.md"),
        rootProject.file("dev/checks/support/model/model.mjs"), rootProject.file("dev/checks/support/model/documented-machine.mjs"))
    outputs.file(layout.buildDirectory.file("model-resolution-trace.json"))
}
