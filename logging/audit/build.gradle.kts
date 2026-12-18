plugins {
    kotlin("jvm")
    `java-library`
}
kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }
sourceSets.test { resources.setSrcDirs(listOf("test/resources")) }
dependencies {
    api(project(":data"))
    api(project(":runtime:api"))
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
    testImplementation("org.json:json:20240303")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    testImplementation("junit:junit:4.13.2")
}
