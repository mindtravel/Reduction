plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
}

dependencies {
    api(project(":runtime:api"))
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
}
tasks.jar { archiveBaseName.set("task-delivery") }
