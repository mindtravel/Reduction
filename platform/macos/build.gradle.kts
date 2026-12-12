plugins {
    id("org.jetbrains.kotlin.jvm")
    distribution
}

sourceSets.main {
    kotlin.setSrcDirs(listOf("src"))
    resources.setSrcDirs(listOf("resources"))
}

dependencies {
    implementation(project(":runtime:platform"))
    implementation(project(":platform:desktop-common"))
    implementation(project(":runtime:api"))
    implementation(project(":runtime:workspace"))
    implementation("org.json:json:20240303")
}

kotlin { jvmToolchain(17) }
apply(from = rootProject.file("dev/build/desktop-distribution.gradle.kts"))
tasks.jar { archiveBaseName.set("desktop-macos") }
tasks.processResources { from(rootProject.tasks.named("writeTraceVersion")) }
