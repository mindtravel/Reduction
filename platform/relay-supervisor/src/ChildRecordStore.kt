package com.mindtravel.reduction.platform.relaysupervisor

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant

/**
 * Durable record of the children this supervisor launched. A supervisor that is killed
 * cannot run its shutdown hook, so the next supervisor resolves `pid + start instant`
 * against `public-sync/children.json` and terminates survivors before it starts new ones.
 *
 * This file is the sole source of truth for stale-child cleanup. `status.json` is a
 * read-only status report for tools and may lag an exit; it is never consulted here.
 *
 * The start instant is what makes this safe on platforms that reuse process ids: a live
 * process with a different start instant is never touched.
 */
class ChildRecordStore(installDir: Path) {
    val file: Path = installDir.toAbsolutePath().normalize()
        .resolve("public-sync")
        .resolve(FILE_NAME)

    private data class Record(val pid: Long, val start: Instant)

    private val records = linkedMapOf<Child, Record>()

    @Synchronized
    fun record(child: Child, pid: Long, startInstant: Instant) {
        records[child] = Record(pid, startInstant)
        write()
    }

    @Synchronized
    fun forget(child: Child) {
        if (records.remove(child) != null) write()
    }

    @Synchronized
    fun clear() {
        records.clear()
        Files.deleteIfExists(file)
    }

    /** Terminate every recorded child that is still the same process, then clear the file. */
    @Synchronized
    fun terminateStale(): Int {
        val stale = read()
        var terminated = 0
        try {
            for (record in stale) {
                ProcessHandle.of(record.pid).ifPresent { handle ->
                    if (handle.isAlive &&
                        handle.info().startInstant().orElse(null) == record.start
                    ) {
                        handle.destroyForcibly()
                        terminated++
                    }
                }
            }
        } finally {
            clear()
        }
        return terminated
    }

    private fun read(): List<Record> {
        if (!Files.exists(file)) return emptyList()
        return try {
            val text = Files.readString(file, StandardCharsets.UTF_8)
            val children = JSONObject(text).optJSONArray("children") ?: JSONArray()
            (0 until children.length()).mapNotNull { index ->
                val value = children.optJSONObject(index) ?: return@mapNotNull null
                if (!value.has("pid")) return@mapNotNull null
                val pid = value.optLong("pid", -1)
                if (pid <= 0) return@mapNotNull null
                val start = value.optString("start", "")
                Record(pid, if (start.isEmpty()) Instant.EPOCH else Instant.parse(start))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun write() {
        if (records.isEmpty()) {
            Files.deleteIfExists(file)
            return
        }
        val children = JSONArray()
        for ((child, record) in records) {
            children.put(
                JSONObject()
                    .put("role", child.name)
                    .put("pid", record.pid)
                    .put("start", record.start.toString()),
            )
        }
        val text = JSONObject()
            .put("schema", SCHEMA)
            .put("children", children)
            .toString()
        Files.createDirectories(file.parent)
        val temp = file.parent.resolve("${file.fileName}.${System.nanoTime()}.tmp")
        try {
            Files.writeString(temp, text, StandardCharsets.UTF_8)
            try {
                Files.move(
                    temp,
                    file,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    companion object {
        const val FILE_NAME = "children.json"
        const val SCHEMA = 1
    }
}
