plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    compilerOptions.moduleName.set("tool-support")
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
}
sourceSets.test { resources.srcDir("test/resources") }

dependencies {
    api(project(":runtime:api"))
    api("org.json:json:20240303")

    testImplementation("junit:junit:4.13.2")
}
tasks.jar { archiveBaseName.set("tool-support") }
