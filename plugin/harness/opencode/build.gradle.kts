plugins {
    kotlin("jvm")
    id("java-library")
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir("test") }
}
sourceSets.main { resources.srcDir("resources") }

dependencies {
    api(project(":runtime:platform"))
    implementation(project(":runtime:api"))
    api(project(":runtime:loading"))
    api(project(":runtime:permissions"))
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}

tasks.jar { archiveBaseName.set("opencode") }
