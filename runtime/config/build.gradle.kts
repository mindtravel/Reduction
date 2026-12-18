plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
    sourceSets.named("testFixtures") { kotlin.setSrcDirs(listOf("testFixtures")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }

dependencies {
    api(project(":runtime:permissions"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")

    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
}

val bundleReleaseDefaults by tasks.registering(Sync::class) {
    from(rootProject.layout.projectDirectory.dir("dev/release/config")) {
        include("settings.json")
        into("release")
    }
    into(layout.buildDirectory.dir("generated/releaseResources"))
}
sourceSets.main { resources.srcDir(bundleReleaseDefaults) }
