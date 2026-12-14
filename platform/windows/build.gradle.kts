import groovy.json.JsonOutput
import java.io.File
import org.gradle.api.distribution.DistributionContainer
import org.gradle.api.plugins.JavaApplication
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService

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

// The acceptance Java sources were compiled only by the Windows checks, so a moved class went
// unnoticed until packaging. Compile them against the installed jars on every host; nothing runs.
val windowsCheckJavaSources = fileTree(rootProject.file("dev/checks/platform/windows")) { include("*.java") }
val javaToolchains = extensions.getByType<JavaToolchainService>()
val verifyWindowsCheckSources by tasks.registering {
    group = "verification"
    description = "Compile the Windows acceptance Java sources against the installed distribution on any host."
    dependsOn(tasks.named("installDist"))
    inputs.files(windowsCheckJavaSources).withPathSensitivity(PathSensitivity.RELATIVE)
    val installedLib = layout.buildDirectory.dir("install/reduction/lib")
    inputs.files(fileTree(installedLib.get().asFile) { include("*.jar") }).withPathSensitivity(PathSensitivity.RELATIVE)
    val output = layout.buildDirectory.dir("check-sources/windows")
    outputs.dir(output)
    doLast {
        val sources = windowsCheckJavaSources.files
        check(sources.isNotEmpty()) { "No Windows acceptance Java sources were found." }
        val jars = installedLib.get().asFile.listFiles { file -> file.isFile && file.extension == "jar" }
            .orEmpty().sortedBy { it.name }
        check(jars.isNotEmpty()) { "The installed distribution has no jars: ${installedLib.get().asFile}" }
        val compiler = javaToolchains
            .launcherFor { languageVersion.set(JavaLanguageVersion.of(17)) }.get()
            .metadata.installationPath.file("bin/javac").asFile
        val classes = output.get().asFile.apply { deleteRecursively(); mkdirs() }
        exec {
            executable(compiler.absolutePath)
            args("-encoding", "UTF-8", "-classpath",
                jars.joinToString(File.pathSeparator) { it.absolutePath }, "-d", classes.absolutePath)
            args(sources.map { it.absolutePath })
        }
    }
}

tasks.check { dependsOn(verifyWindowsCheckSources) }

// The same end-to-end command cases the Windows acceptance runs, driven here through the real
// host Shell tool against the real Linux/WSL sandbox. It shares one Java source with
// WORKSPACEHOST01; a host that cannot start Bubblewrap under systemd records the task as not run.
val verifyHostCommandContract by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Run the host Shell tool against the real WSL sandbox for the shared command cases."
    dependsOn(verifyWindowsCheckSources)
    classpath = files(layout.buildDirectory.dir("check-sources/windows")) +
        fileTree(layout.buildDirectory.dir("install/reduction/lib")) { include("*.jar") }
    mainClass.set("HostCommandContract")
    val scratch = layout.buildDirectory.dir("host-command-contract").get().asFile
    doFirst { scratch.deleteRecursively(); scratch.mkdirs() }
    args = listOf(
        "--platform", "linux",
        "--python", "/usr/bin/python3",
        "--supervisor", rootProject.file("platform/wsl/resources/workspace-supervisor.py").absolutePath,
        "--root", scratch.absolutePath,
    )
    onlyIf {
        System.getProperty("os.name").equals("Linux", ignoreCase = true) &&
            file("/usr/bin/systemd-run").exists() && file("/usr/bin/bwrap").exists() &&
            file("/usr/bin/python3").exists()
    }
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
