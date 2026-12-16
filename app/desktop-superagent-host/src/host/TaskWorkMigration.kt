package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/**
 * Moves unfinished tickets' task work directories and artifact drafts from the old hidden state
 * folder to the sibling task work root. Every step writes a receipt; a later start retries what
 * an interrupted process left behind. A failed entry keeps its old directory untouched and is
 * reported on the task, so no file is lost.
 */
internal class TaskWorkMigration(
    private val oldStateDirectory: File,
    private val oldDataDirectory: File,
    private val newRoot: File,
    private val receiptFile: File,
    private val bindingId: String,
    private val observe: (String) -> Unit = {},
    /** False forces the copy-and-verify path; tests use it to exercise a cross-volume move. */
    private val sameVolume: (Path, Path) -> Boolean = { source, targetParent ->
        runCatching { Files.getFileStore(source) == Files.getFileStore(targetParent) }.getOrDefault(false)
    },
) {
    private val oldWork = File(oldStateDirectory, "work").toPath()
    private val taskDirectories = TaskWorkDirectory(File(oldStateDirectory, "work"))
    private val newWork = File(newRoot, "work").toPath()
    private val oldArtifacts = File(oldStateDirectory, "work-artifacts").toPath()
    private val newArtifacts = File(newRoot, "work-artifacts").toPath()
    private val newRootPath = newRoot.canonicalFile.toPath()

    /**
     * Runs one migration pass. No failure, including a receipt write, may keep the workspace from
     * opening: a later start retries everything it did not record as complete.
     */
    fun run(store: Store) {
        try {
            migrate(store)
        } catch (failure: Throwable) {
            observe("task work migration stopped: " +
                (failure.message?.takeIf(String::isNotBlank) ?: failure.javaClass.simpleName))
        }
    }

    private fun migrate(store: Store) {
        val receipt = loadReceipt()
        val entries = linkedMapOf<String, JSONObject>()
        val previous = receipt.optJSONArray("entries")
        if (previous != null) for (index in 0 until previous.length()) {
            val row = previous.optJSONObject(index) ?: continue
            val identity = row.optString("key")
            if (identity.isNotEmpty()) entries[identity] = row
        }
        var changed = false
        fun record(entry: JSONObject) {
            entries[entry.getString("key")] = entry
            changed = true
            writeReceipt(entries, "in-progress")
        }

        val open = store.tickets.open()
        val identities = open.associate { ticket ->
            key("work-artifacts", bindingId, ticket.id) to ticket.id
        } + ((store.get("master-id") as? String)?.let { listOf(key("work-artifacts", bindingId, it) to it) } ?: emptyList())
        val failedTickets = linkedMapOf<String, JSONObject>()

        fun ticketFailure(ticketId: String, detail: String, from: Path, to: Path) {
            val record = JSONObject().put("status", "failed")
                .put("message", "旧文件仍留在原来的位置，还没有移到新位置")
                .put("detail", detail).put("from", from.toString()).put("to", to.toString())
                .put("at", instantTime(Instant.now()))
            failedTickets[ticketId] = record
            runCatching { store.set(MIGRATION_FAILURE_PREFIX + ticketId, record) }
            observe("task work migration failed for $ticketId: $detail")
        }

        fun migrate(kind: String, key: String, source: Path, target: Path, ticketId: String?, displayName: String): Boolean {
            val row = JSONObject().put("key", key).put("kind", kind).put("from", source.toString())
                .put("to", target.toString()).put("at", instantTime(Instant.now()))
                .also { if (ticketId != null) it.put("ticketId", ticketId) }
            return try {
                val result = moveOrRebase(source, target, newRootPath)
                row.put("status", result)
                if (result != "failed") row.remove("error") else row.put("error", "move failed")
                record(row)
                true
            } catch (failure: Throwable) {
                val detail = failure.message?.takeIf(String::isNotBlank) ?: failure.javaClass.simpleName
                row.put("status", "failed").put("error", detail)
                record(row)
                if (ticketId != null) ticketFailure(ticketId, detail, source, target)
                else observe("task work migration failed for $displayName: $detail")
                false
            }
        }

        // Stop hosts that used to keep command staging under the hidden runtime directory.
        migrate("staging", "aux:command-staging", File(oldDataDirectory, "native-runtime/command-staging").toPath(),
            File(newRoot, "command-staging").toPath(), null, "command-staging")
        migrate("orchestrator", "aux:orchestrator-work", File(oldStateDirectory, "orchestrator-work").toPath(),
            File(newRoot, "orchestrator-work").toPath(), null, "orchestrator-work")
        migrate("mcp", "aux:mcp-queries", File(oldStateDirectory, "work/mcp-queries").toPath(),
            File(newRoot, "mcp-queries").toPath(), null, "mcp-queries")

        val oldWorkPath = oldWork.toAbsolutePath().normalize()
        for (ticket in open) {
            val execution = ticket.execution ?: continue
            val oldPath = File(execution.directory).toPath().toAbsolutePath().normalize()
            if (oldPath.parent != oldWorkPath) continue
            val target = newWork.resolve(oldPath.fileName.toString()).normalize()
            val key = "task:${ticket.id}"
            val existing = entries[key]
            val result = try {
                val outcome = moveOrRebase(oldPath, target, newRootPath) { source ->
                    taskDirectories.delete(ticket.id, oldPath.toFile(), source.toFile())
                }
                if (outcome != "failed") {
                    if (oldPath.toString() != target.toString()) {
                        ticket.execution = execution.copy(directory = target.toString())
                        store.tickets.save(ticket)
                    }
                    runCatching { store.delete(MIGRATION_FAILURE_PREFIX + ticket.id) }
                }
                outcome
            } catch (failure: Throwable) {
                val detail = failure.message?.takeIf(String::isNotBlank) ?: failure.javaClass.simpleName
                val row = JSONObject().put("key", key).put("kind", "task").put("ticketId", ticket.id)
                    .put("from", oldPath.toString()).put("to", target.toString())
                    .put("status", "failed").put("error", detail).put("at", instantTime(Instant.now()))
                record(row)
                ticketFailure(ticket.id, detail, oldPath, target)
                "failed"
            }
            if (result != "failed" && (existing?.optString("status") != result || existing.optString("to") != target.toString())) {
                record(JSONObject().put("key", key).put("kind", "task").put("ticketId", ticket.id)
                    .put("from", oldPath.toString()).put("to", target.toString())
                    .put("status", result).put("at", instantTime(Instant.now())))
            }
        }

        val oldArtifactsPath = oldArtifacts.toAbsolutePath().normalize()
        val artifactKeys = store.keys("work-artifacts:").sorted()
        val seenIdentities = linkedSetOf<String>()
        for (recordKey in artifactKeys) {
            val identity = recordKey.removePrefix("work-artifacts:")
            val stored = store.get(recordKey) as? JSONObject ?: continue
            val configured = stored.optString("artifactDir").takeIf(String::isNotBlank)
            val source = configured?.let { File(it).toPath().toAbsolutePath().normalize() }
                ?: oldArtifactsPath.resolve(identity)
            if (source != oldArtifactsPath.resolve(identity) && !source.startsWith(oldArtifactsPath)) continue
            seenIdentities += identity
            // An artifact belongs to a task; a finished task keeps its drafts beside its old work.
            val ticketId = identities[identity] ?: continue
            val target = newArtifacts.resolve(identity).normalize()
            val ok = try {
                val outcome = moveOrRebase(source, target, newRootPath)
                if (outcome != "failed") {
                    stored.put("artifactDir", target.toString())
                    store.set(recordKey, stored)
                    record(JSONObject().put("key", "artifact:$identity").put("kind", "artifact")
                        .also { if (ticketId != null) it.put("ticketId", ticketId) }
                        .put("from", source.toString()).put("to", target.toString())
                        .put("status", outcome).put("at", instantTime(Instant.now())))
                }
                outcome != "failed"
            } catch (failure: Throwable) {
                val detail = failure.message?.takeIf(String::isNotBlank) ?: failure.javaClass.simpleName
                record(JSONObject().put("key", "artifact:$identity").put("kind", "artifact")
                    .also { if (ticketId != null) it.put("ticketId", ticketId) }
                    .put("from", source.toString()).put("to", target.toString())
                    .put("status", "failed").put("error", detail).put("at", instantTime(Instant.now())))
                if (ticketId != null) ticketFailure(ticketId, detail, source, target)
                else observe("task work migration failed for artifact $identity: $detail")
                false
            }
            if (!ok) continue
        }
        // Directories written before a record was ever saved still move with the same rule.
        val oldChildren = if (Files.isDirectory(oldArtifactsPath, NOFOLLOW_LINKS)) {
            Files.list(oldArtifactsPath).use { stream -> stream.toList() }
        } else emptyList()
        for (source in oldChildren.sortedBy { it.fileName.toString() }) {
            val name = source.fileName.toString()
            if (name in seenIdentities || name !in identities || Files.isSymbolicLink(source)) continue
            val target = newArtifacts.resolve(name).normalize()
            migrate("artifact", "artifact:$name", source, target, identities[name], "artifact $name")
        }

        if (changed || !receiptFile.isFile) {
            val failed = entries.values.any { it.optString("status") == "failed" }
            writeReceipt(entries, if (failed) "partial" else "completed")
        }
    }

    /** True when the two trees have the same entries, link targets and file bytes. */
    private fun identicalTrees(first: Path, second: Path): Boolean {
        val left = treeEntries(first)
        val right = treeEntries(second)
        if (left.keys != right.keys) return false
        for ((relative, kind) in left) {
            val other = right.getValue(relative)
            if (kind != other) return false
            val a = first.resolve(relative)
            val b = second.resolve(relative)
            if (kind == "link") {
                if (Files.readSymbolicLink(a) != Files.readSymbolicLink(b)) return false
            } else if (kind == "file") {
                if (Files.size(a) != Files.size(b)) return false
                if (Files.mismatch(a, b) != -1L) return false
            }
        }
        return true
    }

    private fun treeEntries(root: Path): Map<String, String> {
        val result = linkedMapOf<String, String>()
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val linked = Files.isSymbolicLink(dir)
                if (dir != root) result[normalizeRelative(root.relativize(dir))] = if (linked) "link" else "dir"
                return if (linked) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val relative = normalizeRelative(root.relativize(file))
                result[relative] = when {
                    Files.isSymbolicLink(file) -> "link"
                    else -> "file"
                }
                return FileVisitResult.CONTINUE
            }
        })
        return result
    }

    private fun normalizeRelative(path: Path): String = path.joinToString("/") { it.toString() }

    private fun moveOrRebase(source: Path, target: Path, root: Path,
                             removeSource: (Path) -> Unit = ::deleteTree): String {
        require(target.normalize().startsWith(root)) { "Migration target is outside the task work root: $target" }
        require(target.parent != null) { "Migration target has no parent: $target" }
        Files.createDirectories(target.parent)
        removeStaleTemporaries(target)
        if (!Files.exists(source, NOFOLLOW_LINKS)) {
            return if (Files.exists(target, NOFOLLOW_LINKS)) "already-moved" else "rebased"
        }
        if (Files.isSymbolicLink(source)) throw IOException("Migration source is a symbolic link: $source")
        if (!Files.isDirectory(source, NOFOLLOW_LINKS)) throw IOException("Migration source is not a directory: $source")
        if (Files.exists(target, NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(target) || !Files.isDirectory(target, NOFOLLOW_LINKS))
                throw IOException("Migration target is not a folder: $target")
            if (!identicalTrees(source, target))
                throw IOException("Both the old and new folders exist with different contents: $source -> $target")
            removeSource(source)
            return "completed-copy"
        }
        if (sameVolume(source, target.parent)) {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
                return "moved"
            } catch (_: AtomicMoveNotSupportedException) {
            } catch (failure: IOException) {
                if (Files.exists(target, NOFOLLOW_LINKS)) throw failure
            }
        }
        val temporary = target.parent.resolve(".migrating-" + target.fileName + "-" + UUID.randomUUID())
        try {
            copyTree(source, temporary)
            if (!identicalTrees(source, temporary)) throw IOException("Copied task files did not verify: $source -> $target")
            try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(temporary, target) }
            if (!Files.exists(target, NOFOLLOW_LINKS)) throw IOException("Moved task folder is missing: $target")
            removeSource(source)
            return "copied-and-removed"
        } finally {
            if (Files.exists(temporary, NOFOLLOW_LINKS)) deleteTree(temporary)
        }
    }

    /** A killed copy leaves `.migrating-<name>-<uuid>` under the new root; the next pass removes it. */
    private fun removeStaleTemporaries(target: Path) {
        val parent = target.parent ?: return
        if (!Files.isDirectory(parent, NOFOLLOW_LINKS)) return
        val prefix = ".migrating-" + target.fileName + "-"
        Files.list(parent).use { stream ->
            for (candidate in stream.toList()) {
                if (candidate.fileName.toString().startsWith(prefix)) deleteTree(candidate)
            }
        }
    }

    private fun copyTree(source: Path, target: Path) {
        Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val destination = target.resolve(source.relativize(dir))
                if (Files.isSymbolicLink(dir)) {
                    // A directory link moves as the link itself; its target is never entered.
                    Files.createDirectories(destination.parent)
                    Files.createSymbolicLink(destination, Files.readSymbolicLink(dir))
                    return FileVisitResult.SKIP_SUBTREE
                }
                Files.createDirectories(destination)
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val destination = target.resolve(source.relativize(file))
                if (Files.isSymbolicLink(file)) Files.createSymbolicLink(destination, Files.readSymbolicLink(file))
                else Files.copy(file, destination, StandardCopyOption.COPY_ATTRIBUTES, NOFOLLOW_LINKS)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun deleteTree(path: Path) {
        if (!Files.exists(path, NOFOLLOW_LINKS)) return
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file); return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.deleteIfExists(dir); return FileVisitResult.CONTINUE
            }
        })
    }

    private fun loadReceipt(): JSONObject =
        if (!receiptFile.isFile) JSONObject()
        else runCatching { JSONObject(receiptFile.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())

    private fun writeReceipt(entries: Map<String, JSONObject>, status: String) {
        val value = JSONObject()
            .put("schema", 1)
            .put("from", oldStateDirectory.absolutePath)
            .put("to", newRoot.absolutePath)
            .put("status", status)
            .put("updatedAt", instantTime(Instant.now()))
            .put("entries", JSONArray(entries.values.sortedBy { it.optString("key") }))
        val parent = receiptFile.absoluteFile.parentFile ?: return
        Files.createDirectories(parent.toPath())
        val temporary = File(parent, receiptFile.name + "." + UUID.randomUUID() + ".tmp")
        try {
            temporary.writeText(value.toString(2) + "\n", Charsets.UTF_8)
            try { Files.move(temporary.toPath(), receiptFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(temporary.toPath(), receiptFile.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        } finally {
            Files.deleteIfExists(temporary.toPath())
        }
    }

    companion object {
        const val MIGRATION_FAILURE_PREFIX = "task-work-migration:"
    }
}

/**
 * The one task-directory deletion guard. The directory must be the one registered on this task's
 * record and a direct child of the task work root; links and other tasks' folders are refused
 * before any file is touched. The directory name is whatever the task itself chose, so the record
 * is the authority, not a name suffix.
 */
internal class TaskWorkDirectory(private val workRoot: File) {
    private val base = workRoot.canonicalFile.toPath()

    fun delete(ticketId: String, registered: File, directory: File) {
        val target = directory.toPath().toAbsolutePath().normalize()
        require(target.parent == base && target != base) { "Task directory is outside the task work root" }
        require(registered.canonicalFile.toPath() == target) { "Task directory belongs to another task" }
        var current = base
        for (part in base.relativize(target)) {
            current = current.resolve(part)
            require(!Files.isSymbolicLink(current)) { "Task directory follows a symbolic link" }
        }
        if (!Files.exists(target, NOFOLLOW_LINKS)) return
        require(Files.isDirectory(target, NOFOLLOW_LINKS)) { "Task path is not a folder" }
        require(target.toRealPath().startsWith(base.toRealPath())) { "Task directory leaves the task work root" }
        Files.walkFileTree(target, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file); return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.deleteIfExists(dir); return FileVisitResult.CONTINUE
            }
        })
    }
}
