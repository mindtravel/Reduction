plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources/android/raw")) }
// Keep the cue-containing distribution artifact identity while the module follows its owner path.
base { archivesName.set("media") }

dependencies {
    api(project(":plugin:standard:settings"))
    api(project(":runtime:api"))
    api(project(":runtime:loading"))
    api(project(":plugin:model:adapters"))
    api(project(":data"))
    api(project(":logging:audit"))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    compileOnly("org.json:json:20240303")
    compileOnly("androidx.annotation:annotation-jvm:1.8.1")
}

// Fixed tests remain colocated with the production module after the source-root move.
kotlin { sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) } }
sourceSets.test { resources.srcDir("test/resources") }
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
