plugins {
    kotlin("jvm")
    `java-library`
}

// Shared by the model plugins: the bound session base and the Responses wire. A library, not a plugin.
kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
}

dependencies {
    api(project(":runtime:api"))
    api(project(":runtime:http"))
    compileOnly("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
tasks.jar { archiveBaseName.set("model-support") }
