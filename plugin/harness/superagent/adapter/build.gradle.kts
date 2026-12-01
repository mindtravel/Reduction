plugins {
    kotlin("jvm")
    id("java-library")
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir(rootProject.file("tests/plugin/harness/superagent/adapter/test")) }
}

dependencies {
    api(project(":plugin:harness:superagent:runtime"))
    api(project(":runtime:loading"))
    implementation(project(":plugin:standard:agent-company"))
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    testImplementation("junit:junit:4.13.2")
}

tasks.jar { archiveBaseName.set("superagent-adapter") }
