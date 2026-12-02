import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.LibraryElements
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins { kotlin("jvm") }

kotlin {
    jvmToolchain(17)
    sourceSets.test { kotlin.setSrcDirs(listOf("test")) }
}

dependencies {
    testImplementation(project(":runtime:platform"))
    testImplementation(testFixtures(project(":plugin:standard:cards")))
    testImplementation(project(":app:desktop-host"))
    testImplementation(project(":platform:desktop-common"))
    testImplementation(project(":data"))
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation(project(":plugin:harness:opencode"))
    testImplementation(project(":plugin:standard:cards"))
    testImplementation(project(":runtime:api"))
    testImplementation(project(":runtime:loading"))
    testImplementation(project(":plugin:tool:workspace"))
    testImplementation(project(":plugin:tool:github"))
    testImplementation("org.json:json:20240303")
    testRuntimeOnly(project(":platform:wsl"))
}

// The probe drives the application's Kotlin-internal desktop UI on the WSL provider.
configurations.testCompileClasspath {
    attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
}
val host = configurations.testCompileClasspath.get().incoming.artifactView {
    componentFilter { it is ProjectComponentIdentifier && it.projectPath == ":app:desktop-host" }
}.files
tasks.named<KotlinCompile>("compileTestKotlin") {
    dependsOn(host)
    compilerOptions.freeCompilerArgs.add(provider { "-Xfriend-paths=" + host.singleFile.absolutePath })
}
