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
    api(project(":plugin:model:adapters"))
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
