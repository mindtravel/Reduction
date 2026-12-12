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
    api(project(":runtime:chat"))
    api(project(":runtime:api"))
    implementation(project(":runtime:lifecycle"))
    api(project(":runtime:loading"))
    api(project(":runtime:permissions"))
    api(project(":plugin:harness:shared"))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.json:json:20240303")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    testImplementation("junit:junit:4.13.2")
}
tasks.jar { archiveBaseName.set("legacy-node") }

// Prompt source files are compiled centrally into PromptPack and the original workflow resource paths.
sourceSets.main { resources.exclude("prompts/**") }

// Fixed tests remain colocated with the production module after the source-root move.
sourceSets.test { resources.srcDir("test/resources") }
dependencies {
    testImplementation("org.json:json:20240303")
}

