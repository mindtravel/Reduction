plugins {
    kotlin("jvm")
    id("java-library")
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
}
sourceSets.main { resources.srcDir("resources") }

dependencies {
    api(project(":plugin:standard:settings"))
    api(project(":runtime:api"))
    api(project(":runtime:loading"))
    api(project(":runtime:permissions"))
    implementation("org.json:json:20240303")
}

tasks.jar { archiveBaseName.set("opencode") }
