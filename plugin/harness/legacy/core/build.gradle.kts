plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    compilerOptions.moduleName.set("legacy-core")
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir(rootProject.file("tests/plugin/harness/legacy/core")) }
}

dependencies {
    api(project(":runtime:api"))
    api(project(":runtime:permissions"))
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}
tasks.jar { archiveBaseName.set("legacy-core") }
