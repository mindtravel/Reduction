plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }

dependencies {
    implementation(project(":logging:diagnostics"))
    api(project(":runtime:loading"))
    api(project(":runtime:api"))
    api(project(":data"))

    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
}
