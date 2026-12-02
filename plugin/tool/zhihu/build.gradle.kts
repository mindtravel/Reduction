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

dependencies {
    api(project(":runtime:loading"))
    api(project(":runtime:api"))
    api(project(":plugin:standard:cards"))
    implementation(project(":plugin:tool:support"))
    implementation(files(rootProject.file("dev/build/vendor/markdown/jsoup-1.18.3.jar")))
    implementation("org.json:json:20240303")

    testImplementation("junit:junit:4.13.2")
}
