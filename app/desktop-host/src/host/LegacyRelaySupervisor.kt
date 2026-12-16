package com.mindtravel.reduction.app.desktophost.host

import org.json.JSONObject
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Retires the relay supervisor left by a previous Windows installation. Its files are the
 * ones it wrote: a held `public-sync/supervisor.lock` and its PID/start time in `status.json`.
 * A recognized supervisor is asked to stop through the same `supervisor.stop` marker it polls;
 * an unrecognized holder is reported and left alone.
 */
object LegacyRelaySupervisor {
    data class Result(val outcome: String, val message: String)

    fun retire(root: File, waitMillis: Long = 5_000L): Result? {
        val directory = File(root, "public-sync")
        if (!directory.isDirectory) return null
        val lockFile = File(directory, "supervisor.lock")
        if (isLockFree(lockFile)) return null
        val status = runCatching { JSONObject(File(directory, "status.json").readText(Charsets.UTF_8)) }.getOrNull()
        val supervisor = status?.optJSONObject("supervisor")
        val pid = supervisor?.optLong("pid", -1L) ?: -1L
        val started = supervisor?.optString("startedAt").orEmpty().let { value ->
            runCatching { Instant.parse(value) }.getOrNull()
        }
        val handle = if (pid > 0) ProcessHandle.of(pid).orElse(null) else null
        val identityMatches = handle != null && handle.isAlive && started != null && started.isAfter(Instant.EPOCH) &&
            handle.info().startInstant().orElse(null)?.let { processStart ->
                val delta = Duration.between(processStart, started).abs()
                delta <= Duration.ofSeconds(10)
            } == true
        if (!identityMatches) {
            val message = "检测到无法识别的旧中继监督进程，未结束它。请确认后手动关闭。"
            return Result("unrecognized", message)
        }
        val marker = File(directory, "supervisor.stop")
        return try {
            directory.mkdirs()
            marker.writeText("stop", StandardCharsets.UTF_8)
            val exited = runCatching { handle!!.onExit().get(waitMillis, TimeUnit.MILLISECONDS) }.isSuccess
            val released = lockAvailable(lockFile, waitMillis = if (exited) 500L else 0L)
            if (exited && released) {
                marker.delete()
                Result("stopped", "已按正常退出通路结束后台遗留的中继监督进程。")
            } else {
                Result("requested", "已通知旧中继监督进程退出，它还在收尾。")
            }
        } catch (error: Exception) {
            Result("requested", "已通知旧中继监督进程退出，它还在收尾。")
        }
    }

    /** True when no process holds the supervisor lock; the probe channel is always closed. */
    private fun isLockFree(file: File): Boolean = lockAvailable(file, waitMillis = 0L)

    private fun lockAvailable(file: File, waitMillis: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis.coerceAtLeast(0))
        while (true) {
            val available = try {
                file.parentFile?.mkdirs()
                FileChannel.open(file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                    val lock: FileLock? = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null } catch (_: Exception) { null }
                    if (lock == null) false else { runCatching { lock.release() }; true }
                }
            } catch (_: Exception) { false }
            if (available) return true
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return false
            Thread.sleep(minOf(50L, TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L)))
        }
    }
}
