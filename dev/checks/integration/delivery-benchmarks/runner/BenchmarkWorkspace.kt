package com.mindtravel.reduction.checks.deliverybenchmarks

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** A private workspace snapshot a case starts from; the content stays under the ignored local root. */
internal data class BenchmarkWorkspace(
    val localPath: String,
    val sha256: String,
    val files: Int,
    val name: String,
    val note: String,
)

internal object WorkspaceSnapshots {
    const val LOCAL_ROOT = "dev/local/delivery-benchmarks"
    const val DEFAULT_AGENTS =
        "Work inside this workspace. Read what you need, run the tools you need, and leave the requested deliverable here."

    /**
     * Resolves and verifies the snapshot before anything is sent. The digest is the one the operator
     * records with:
     * `cd <snapshot> && find . -type f -print0 | sort -z | xargs -0 sha256sum | sha256sum`.
     */
    fun snapshot(projectRoot: File, workspace: BenchmarkWorkspace): File {
        require(!File(workspace.localPath).isAbsolute) {
            "Workspace snapshot ${workspace.localPath} must be relative to the repository root"
        }
        val localRoot = File(projectRoot, LOCAL_ROOT).canonicalFile
        val snapshot = File(projectRoot, workspace.localPath).canonicalFile
        require(snapshot.path == localRoot.path || snapshot.path.startsWith(localRoot.path + File.separator)) {
            "Workspace snapshot ${workspace.localPath} must lie under $LOCAL_ROOT/"
        }
        require(snapshot.isDirectory) {
            "Missing workspace snapshot ${workspace.localPath} (expected sha256 ${workspace.sha256.take(12)}…)"
        }
        val found = digest(snapshot)
        require(found == workspace.sha256.lowercase()) {
            "${workspace.localPath} does not match the recorded sha256 (expected ${workspace.sha256.take(12)}…, found ${found.take(12)}…)"
        }
        return snapshot
    }

    /** The same digest as the shell pipeline, computed from sorted `./a/b` lines without a shell. */
    fun digest(root: File): String {
        val base = root.canonicalFile
        require(base.isDirectory) { "Not a workspace snapshot directory: ${root.path}" }
        val lines = regularFiles(base).map { file ->
            val relative = file.relativeTo(base).path.replace(File.separatorChar, '/')
            "./$relative" to fileDigest(file)
        }.sortedWith { left, right -> compareBytes(left.first, right.first) }
        val overall = MessageDigest.getInstance("SHA-256")
        for ((path, hex) in lines) overall.update("$hex  $path\n".toByteArray(StandardCharsets.UTF_8))
        return hex(overall.digest())
    }

    /** Copies the snapshot's contents into the case workspace without touching the snapshot itself. */
    fun copyInto(snapshot: File, workspace: File) {
        require(snapshot.isDirectory) { "Not a workspace snapshot directory: ${snapshot.path}" }
        workspace.mkdirs()
        val base = snapshot.canonicalFile.toPath()
        Files.walk(base).use { paths ->
            paths.forEach { path ->
                val relative = base.relativize(path)
                if (relative.toString().isEmpty()) return@forEach
                val target = File(workspace, relative.toString())
                when {
                    Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> target.mkdirs()
                    Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) -> {
                        target.parentFile?.mkdirs()
                        Files.copy(path, target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
                    }
                }
            }
        }
    }

    /** The benchmark's placeholder exists only when the case brought no AGENTS.md of its own. */
    fun ensureAgents(workspace: File) {
        workspace.mkdirs()
        val agents = File(workspace, "AGENTS.md")
        if (!agents.exists()) agents.writeText(DEFAULT_AGENTS)
    }

    /** Relative paths of every regular file, so snapshot inputs are not mistaken for new reports. */
    fun relativeFiles(root: File): Set<String> {
        val base = root.canonicalFile
        return regularFiles(base).map { it.relativeTo(base).path.replace(File.separatorChar, '/') }.toSet()
    }

    private fun regularFiles(root: File): List<File> {
        val base = root.canonicalFile.toPath()
        return Files.walk(base).use { paths ->
            paths.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.map { it.toFile() }.toList()
        }
    }

    private fun fileDigest(file: File): String = hex(
        MessageDigest.getInstance("SHA-256").let { digest ->
            Files.newInputStream(file.toPath()).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest()
        },
    )

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun compareBytes(left: String, right: String): Int {
        val a = left.toByteArray(StandardCharsets.UTF_8)
        val b = right.toByteArray(StandardCharsets.UTF_8)
        val shared = minOf(a.size, b.size)
        for (index in 0 until shared) {
            val difference = (a[index].toInt() and 0xff) - (b[index].toInt() and 0xff)
            if (difference != 0) return difference
        }
        return a.size - b.size
    }
}
