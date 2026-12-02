plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    compilerOptions.moduleName.set("superagent-host")
    sourceSets.main { kotlin.srcDir("src") }
}

dependencies {
    api(project(":runtime:api"))
    api(project(":runtime:loading"))
    api(project(":plugin:harness:superagent:runtime"))
    implementation(project(":plugin:harness:shared"))
    compileOnly("org.json:json:20240303")
}
tasks.jar { archiveBaseName.set("superagent-host") }
