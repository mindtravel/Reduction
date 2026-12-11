plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(17)
    compilerOptions.moduleName.set("runtime-platform")
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.named("testFixtures") { kotlin.setSrcDirs(listOf("testFixtures")) }
}

dependencies {
    api(project(":runtime:api"))
    api(project(":runtime:workspace"))
    api(project(":runtime:loading"))
    compileOnly("org.json:json:20240303")
}

tasks.jar { archiveBaseName.set("platform-contracts") }
