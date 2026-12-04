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
    compileOnly("org.json:json:20240303")
}
tasks.jar { archiveBaseName.set("task-delivery") }
