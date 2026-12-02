plugins {
    kotlin("jvm")
    id("java-library")
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf(rootProject.file("tests/app/assembly"))) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }
sourceSets.test { resources.setSrcDirs(listOf(rootProject.file("tests/app/assembly/resources"))) }
base { archivesName.set("assembly") }

dependencies {
    api(project(":plugin:standard:settings"))
    api(project(":runtime:api"))
    api(project(":runtime:permissions"))
    compileOnly("org.json:json:20240303")
    compileOnly("androidx.annotation:annotation-jvm:1.8.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
