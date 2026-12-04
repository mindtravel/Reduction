plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    compilerOptions.moduleName.set("logging-runtime-adapter")
    sourceSets.main { kotlin.srcDir("src") }
}

dependencies {
    api(project(":runtime:api"))
    api(project(":logging:diagnostics"))
    compileOnly("org.json:json:20240303")
}

tasks.jar { archiveBaseName.set("logging-runtime-adapter") }
