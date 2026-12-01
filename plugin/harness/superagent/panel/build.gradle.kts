plugins { base }

val buildSources = rootProject.file("dev/build/superagent-client")
val buildFiles = listOf("build.mjs", "pin.mjs", "package.json", "pnpm-lock.yaml", ".gitattributes")
    .map(buildSources::resolve)
val windows = System.getProperty("os.name").startsWith("Windows")
val linux = System.getProperty("os.name").startsWith("Linux")
val platform = if (windows) "windows" else if (linux) "linux" else System.getProperty("os.name").lowercase()
val toolchain = layout.buildDirectory.dir("toolchain/$platform-${System.getProperty("os.arch")}")
val packageManager = (groovy.json.JsonSlurper().parse(buildSources.resolve("package.json")) as Map<*, *>)["packageManager"] as String
val prepareToolchain by tasks.registering(Exec::class) {
    inputs.files(buildFiles).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(toolchain)
    workingDir(toolchain.get().asFile)
    doFirst {
        project.copy {
            from(buildFiles)
            into(toolchain.get().asFile)
        }
    }
    val npm = if (windows) "npm.cmd" else "npm"
    commandLine(npm, "exec", "--yes", "--package=$packageManager", "--",
        "pnpm", "install", "--frozen-lockfile", "--ignore-scripts", "--prefer-offline")
}
val bundleDirectory = rootProject.layout.buildDirectory.dir("generated/superagent-panel")
val bundle by tasks.registering(Exec::class) {
    group = "build"
    description = "Bundle the pinned SuperAgent panel with the host transport."
    workingDir(rootProject.projectDir)
    dependsOn(prepareToolchain)
    inputs.files(buildFiles).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("ui").withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(bundleDirectory)
    commandLine("node", toolchain.get().file("build.mjs").asFile.absolutePath,
        bundleDirectory.get().asFile.absolutePath, rootProject.projectDir.absolutePath)
}
tasks.assemble { dependsOn(bundle) }
