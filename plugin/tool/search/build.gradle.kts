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
    implementation(project(":runtime:workspace"))
    implementation(files(rootProject.file("dev/build/vendor/markdown/jsoup-1.18.3.jar")))
    api(project(":runtime:loading"))
    api(project(":runtime:api"))

    api("com.squareup.okhttp3:okhttp:4.12.0")
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
