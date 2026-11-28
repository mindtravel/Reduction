plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }

dependencies {
    api(project(":runtime:assembly"))
    api(project(":runtime:api"))
    api(project(":runtime:lifecycle"))
    api(project(":runtime:loading"))
    api(project(":runtime:permissions"))
    api(project(":runtime:privacy"))
    api(project(":plugin:standard:cards:format"))
    api(project(":data"))
    api(project(":logging:audit"))

    compileOnly("org.json:json:20240303")
    compileOnly("androidx.annotation:annotation-jvm:1.8.1")
}

// Prompt source files are compiled centrally into PromptPack and the original workflow resource paths.
sourceSets.main { resources.exclude("prompts/**") }
