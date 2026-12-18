plugins {
    kotlin("jvm")
    `java-library`
}

apply(from = "prompt-resources.gradle.kts")

base { archivesName.set("core") }
kotlin {
    jvmToolchain(17)
    sourceSets.named("main") {
        kotlin.setSrcDirs(listOf("src/common", "src/jvm"))
        kotlin.srcDir(tasks.named("generatePromptPack"))
    }
}
sourceSets.main {
    resources.setSrcDirs(listOf("resources"))
    resources.srcDir(tasks.named("bundleWorkflowDefaults"))
}

dependencies {
    implementation(project(":runtime:api"))
    implementation(project(":runtime:permissions"))
    implementation(project(":logging:diagnostics"))
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
}

kotlin { sourceSets.named("test") { kotlin.setSrcDirs(listOf("test/kotlin")) } }
sourceSets.test { resources.setSrcDirs(listOf("test/resources")) }
dependencies {
    testImplementation(kotlin("test-junit"))
    testImplementation(project(":runtime:api"))
}
