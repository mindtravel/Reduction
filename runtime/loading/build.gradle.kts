plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
    sourceSets.named("testFixtures") { kotlin.setSrcDirs(listOf("testFixtures")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }
sourceSets.test { resources.setSrcDirs(listOf("test/resources")) }
base { archivesName.set("application") }

dependencies {
    implementation(project(":logging:diagnostics"))
    implementation(project(":logging:runtime-adapter"))
    api(project(":runtime:api"))

    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testFixturesCompileOnly("org.json:json:20240303")
    compileOnly("androidx.annotation:annotation-jvm:1.8.1")
}

