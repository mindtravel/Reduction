plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }
base { archivesName.set("application") }

dependencies {
    api(project(":runtime:api"))
    api(project(":runtime:lifecycle"))
    api(project(":data"))

    compileOnly("org.json:json:20240303")
    compileOnly("androidx.annotation:annotation-jvm:1.8.1")
}

val bundleReleaseDefaults by tasks.registering(Sync::class) {
    from(rootProject.layout.projectDirectory.dir("dev/release/config")) {
        include("settings.json", "model-plugins.json")
        into("release")
    }
    into(layout.buildDirectory.dir("generated/releaseResources"))
}
sourceSets.main { resources.srcDir(bundleReleaseDefaults) }
