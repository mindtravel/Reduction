plugins {
    kotlin("jvm")
    id("java-library")
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir("test") }
}

dependencies {
    api(project(":runtime:api"))
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}

tasks.jar { archiveBaseName.set("workspace-tools") }
