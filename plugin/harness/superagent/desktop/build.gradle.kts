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
    api(project(":plugin:harness:superagent:host"))
    api(project(":runtime:chat"))
    implementation(project(":plugin:harness:shared"))
    implementation(project(":runtime:config"))
    implementation(project(":runtime:workspace"))
    implementation(project(":runtime:permissions"))
    implementation(project(":runtime:tool"))
    implementation(project(":runtime:lifecycle"))
    implementation(project(":runtime:platform"))
    implementation(project(":runtime:loading"))
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
}

tasks.jar { archiveBaseName.set("superagent-desktop") }
