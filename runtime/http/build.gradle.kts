plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    compilerOptions.moduleName.set("runtime-http")
    sourceSets.main { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.test { kotlin.setSrcDirs(listOf("test")) }
}
tasks.jar { archiveBaseName.set("runtime-http") }

dependencies {
    api(project(":runtime:api"))
    api("com.squareup.okhttp3:okhttp:4.12.0")
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
