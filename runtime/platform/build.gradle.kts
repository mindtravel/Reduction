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
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
}

tasks.jar { archiveBaseName.set("platform-contracts") }
