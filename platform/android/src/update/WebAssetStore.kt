package com.mindtravel.reduction.platform.android.update

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Published resource directories are immutable. A WebView pins its choice for the process
 * lifetime; a later install can reclaim unreferenced directories, but never a live page's bytes.
 */
internal class WebAssetStore(private val root: File) {
    fun snapshot(select: () -> File?): WebAssetSnapshot = synchronized(lock) {
        val directory = select()?.canonicalFile
        directory?.let { pinned.add(it.path) }
        WebAssetSnapshot(directory)
    }

    fun newStage(): File = synchronized(lock) {
        root.mkdirs()
        Files.createTempDirectory(root.toPath(), ".stage-").toFile().also {
            staging.add(it.canonicalPath)
        }
    }

    fun publish(stage: File, activate: (String) -> Unit): File = synchronized(lock) {
        check(stage.canonicalPath in staging && stage.parentFile?.canonicalFile == root.canonicalFile)
        check(File(stage, "index.html").isFile) { "Resource pack has no index.html" }
        val target = File(root, "pack-" + UUID.randomUUID().toString())
        // A unique target also makes re-downloading the same advertised version safe.
        Files.move(stage.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        staging.remove(stage.canonicalPath)
        // Keep the new directory if activation fails: SharedPreferences can have applied its
        // in-memory value even when commit reports a disk failure. The previous one stays too.
        activate(target.name)
        pruneLocked(target)
        target
    }

    fun discardStage(stage: File) = synchronized(lock) {
        if (staging.remove(stage.canonicalPath)) stage.deleteRecursively()
        Unit
    }

    fun prune(select: () -> File?) = synchronized(lock) { pruneLocked(select()) }

    private fun pruneLocked(active: File?) {
        val keep = pinned + staging + listOfNotNull(active?.canonicalPath)
        root.listFiles()?.forEach { directory ->
            if (!directory.isDirectory || Files.isSymbolicLink(directory.toPath())) return@forEach
            if (directory.name.startsWith(".") && !directory.name.startsWith(".stage-")) return@forEach
            if (directory.canonicalPath !in keep) runCatching { directory.deleteRecursively() }
        }
    }

    companion object {
        private val lock = Any()
        private val pinned = HashSet<String>()
        private val staging = HashSet<String>()
    }
}

/** The same resolver is used by the Android path handler and the JVM byte-read regressions. */
internal class WebAssetSnapshot(private val root: File?) {
    fun file(path: String): File? {
        val directory = root ?: return null
        val relative = path.trimStart('/')
        if (relative.isBlank()) return null
        val file = runCatching { File(directory, relative).canonicalFile }.getOrNull() ?: return null
        return file.takeIf {
            it.path.startsWith(directory.path + File.separator) && it.isFile
        }
    }
}
