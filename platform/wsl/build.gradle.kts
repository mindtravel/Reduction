plugins {
    id("org.jetbrains.kotlin.jvm")
    distribution
}

sourceSets.main {
    kotlin.setSrcDirs(listOf("platform-src"))
    resources.setSrcDirs(listOf("platform-resources"))
}

sourceSets.test { kotlin.setSrcDirs(listOf("test")) }

dependencies {
    implementation(project(":runtime:platform"))
    implementation(project(":platform:desktop-common"))
    implementation(project(":runtime:api"))
    implementation(project(":runtime:workspace"))
    implementation(project(":runtime:loading"))
    implementation(project(":runtime:permissions"))
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(17)
}

apply(from = rootProject.file("dev/build/desktop-distribution.gradle.kts"))

tasks.withType<JavaExec>().configureEach {
    dependsOn(rootProject.tasks.named("assembleWebAssets"))
    environment("REDUCTION_WEB_ASSETS", rootProject.layout.buildDirectory.dir("generated/webAssets").get().asFile.absolutePath)
}

tasks.jar { archiveBaseName.set("desktop-wsl") }
tasks.processResources { from(rootProject.tasks.named("writeTraceVersion")) }

