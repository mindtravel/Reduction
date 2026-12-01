plugins {
    kotlin("jvm")
    id("java-library")
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir(rootProject.file("tests/plugin/standard/agent-company")) }
}

dependencies {
    api(project(":runtime:api"))
    testImplementation("junit:junit:4.13.2")
}

tasks.jar { archiveBaseName.set("agent-company-conversation") }
