import java.security.DigestInputStream
import java.security.MessageDigest

// The fingerprint is the source archive's production files, not a hand-kept include list.
// dev/release/source_archive.py answers from git in a checkout and walks a frozen snapshot;
// this task only hashes that single answer.
val traceResources = rootProject.layout.buildDirectory.dir("generated/traceResources")
val tracePython = providers.environmentVariable("PYTHON").orElse(
    if (System.getProperty("os.name").lowercase().startsWith("windows")) "python" else "python3")
val traceSourcePaths = providers.provider {
    providers.exec {
        workingDir(rootProject.projectDir)
        commandLine(tracePython.get(), "dev/release/source_archive.py",
            "--list-production", rootProject.projectDir.absolutePath)
    }.standardOutput.asText.get().lineSequence().filter { it.isNotBlank() }.toList()
}
val traceSources = traceSourcePaths.map { rootProject.files(it) }

tasks.register("writeTraceVersion") {
    inputs.files(traceSources)
    outputs.dir(traceResources)
    doLast {
        val digest = MessageDigest.getInstance("SHA-256")
        val manifest = traceSources.get().files.sortedBy { it.relativeTo(rootDir).invariantSeparatorsPath }
            .joinToString("\n") { file ->
                file.inputStream().buffered().use { input ->
                    DigestInputStream(input, digest).use { stream ->
                        val buffer = ByteArray(8192)
                        while (stream.read(buffer) != -1) { }
                    }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                "$hash  ${file.relativeTo(rootDir).invariantSeparatorsPath}"
            }
        val directory = traceResources.get().asFile.apply { mkdirs() }
        directory.resolve("reduction-source-manifest.txt").writeText(manifest)
        directory.resolve("reduction-source-version.txt").writeText(
            digest.digest(manifest.toByteArray()).joinToString("") { "%02x".format(it) }
        )
    }
}
