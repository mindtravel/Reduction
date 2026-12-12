import groovy.json.JsonOutput
import org.gradle.api.distribution.DistributionContainer
import org.gradle.api.plugins.JavaApplication
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.testing.Test

plugins {
    id("org.jetbrains.kotlin.jvm")
    distribution
}

// The relay supervisor is a second program shipped in the same package, not a code
// dependency of the Windows backend. Only the distribution's copy spec resolves it.
val relaySupervisorProgram by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}
extra["packagingConfigurations"] = listOf("relaySupervisorProgram")

dependencies {
    implementation(project(":runtime:platform"))
    implementation(project(":platform:desktop-common"))
    implementation(project(":runtime:api"))
    implementation(project(":runtime:loading"))
    implementation(project(":runtime:permissions"))
    implementation("org.json:json:20240303")
    add(relaySupervisorProgram.name, project(":platform:relay-supervisor"))
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") {
        kotlin.setSrcDirs(listOf("src"))
        resources.setSrcDirs(listOf("resources"))
    }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
}
tasks.processResources {
    from(rootProject.tasks.named("writeTraceVersion"))
    filePermissions { unix("rw-r--r--") }
}
tasks.jar { archiveBaseName.set("desktop") }

apply(from = rootProject.file("dev/build/desktop-distribution.gradle.kts"))

// The modules declare their own main classes; this is the only copy the scripts read.
val entryPointsFile = layout.buildDirectory.file("generated/entry-points/entry-points.json")
val writeEntryPoints by tasks.registering {
    group = "build"
    description = "Write the distribution's program entry points from the Gradle model."
    outputs.file(entryPointsFile)
    doLast {
        fun program(path: String, lib: String): Map<String, Any> {
            val module = project(path)
            val mainClass = module.extensions.getByType(JavaApplication::class.java).mainClass.get().toString()
            val jar = module.tasks.named("jar", Jar::class.java).get().archiveFileName.get()
            return linkedMapOf("mainClass" to mainClass, "jar" to jar, "lib" to lib)
        }
        val entryPoints = linkedMapOf(
            "schema" to 1,
            "desktop" to program(":app:desktop-host", "lib"),
            "relaySupervisor" to program(":platform:relay-supervisor", "relay/lib"),
        )
        entryPointsFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(JsonOutput.prettyPrint(JsonOutput.toJson(entryPoints)) + "\n")
        }
    }
}

extensions.configure<DistributionContainer> {
    named("main") {
        contents {
            from(writeEntryPoints)
            into("relay/lib") { from(relaySupervisorProgram) }
        }
    }
}

tasks.named<Test>("test") {
    dependsOn(tasks.named("installDist"))
    systemProperty("reduction.distribution", layout.buildDirectory.dir("install/reduction").get().asFile.absolutePath)
}

// The development launcher reads all installed skins before the distribution resources.
tasks.named<JavaExec>("run") {
    environment("REDUCTION_ROOT", providers.environmentVariable("REDUCTION_ROOT").getOrElse(rootDir.absolutePath))
    classpath = files(rootProject.tasks.named("buildSkins")) + classpath
}
val startupPlatform = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "windows" else "wsl"
val desktopStartupPerformance by tasks.registering(Exec::class) {
    group = "verification"
    description = "Measure desktop startup timing; run explicitly, not in the deterministic release gate."
    dependsOn(":platform:$startupPlatform:installDist",":dev:checks:integration:desktop-windows:testClasses",":plugin:standard:cards:format:prepareCardBrowserDependencies")
    workingDir(rootProject.projectDir)
    commandLine("node","tests/platform/windows/startup/performance.mjs")
}
// Startup timing depends on the machine and load. The release gate keeps only checks whose
// verdict is reproducible from the same source; run this task explicitly for performance work.


tasks.named("compileTestKotlin") {
    dependsOn(":dev:checks:integration:desktop-windows:compileTestKotlin", ":app:desktop-host:compileTestKotlin")
}
tasks.check { dependsOn(":dev:checks:integration:desktop-windows:check") }
