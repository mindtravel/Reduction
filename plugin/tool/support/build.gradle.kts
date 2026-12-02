plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
}

dependencies {
    api(project(":runtime:api"))
    api(project(":plugin:standard:cards"))
    api("org.json:json:20240303")

    testImplementation("junit:junit:4.13.2")
}
tasks.jar { archiveBaseName.set("tool-support") }
