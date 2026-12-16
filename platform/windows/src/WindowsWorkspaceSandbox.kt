package com.mindtravel.reduction.platform.windows

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.process.ChildProcesses
import com.mindtravel.reduction.runtime.workspace.AuthorizedRoot
import com.mindtravel.reduction.runtime.workspace.SandboxCardChannel
import com.mindtravel.reduction.runtime.workspace.SandboxCards
import com.mindtravel.reduction.runtime.workspace.SandboxPolicy
import com.mindtravel.reduction.runtime.workspace.SandboxResult
import com.mindtravel.reduction.runtime.workspace.SandboxWire
import com.mindtravel.reduction.runtime.workspace.SupervisedSandbox
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandRefused
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The Windows sandbox: one stable capability SID per real path, inheritable grants applied once
 * by [reconcile], and a restricted token per command that carries only this command's writable
 * SIDs. Reads and the network are the signed-in user's. The native helper owns all of it; the
 * host only sends the policy and reads the command's exit code.
 */
class WindowsWorkspaceSandbox(
    private val startProcess: () -> Process,
    configDir: File,
) : WorkspaceSandbox {
    private val stateRoot = File(configDir, "native-workspace")

    /**
     * Writable roots whose registration write check failed, with the reason recorded then. This is
     * the only copy: the host never keeps one. [run] refuses such a root before it starts anything;
     * the next successful [reconcile] clears the map.
     */
    @Volatile private var denied: Map<String, String> = emptyMap()
    private val accessLock = Object()
    @Volatile private var reconciling = false

    override fun commandDirectory(hostDirectory: File): String = hostDirectory.path

    @Synchronized override fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>) {
        synchronized(accessLock) { reconciling = true }
        try {
            val roots = JSONArray(authorized.map { root ->
                JSONObject().put("path", root.path.canonicalPath).put("access", root.access.wire)
                    .put("protectGit", root.protectGit)
            })
            val private = JSONArray(protectedRoots.map { it.canonicalPath }.distinct())
            applyAccess(JSONObject().put("op", "reconcile").put("roots", roots).put("privatePaths", private))
            denied = emptyMap()
        } finally {
            synchronized(accessLock) { reconciling = false; accessLock.notifyAll() }
        }
    }

    private fun applyAccess(frame: JSONObject) {
        frame.put("stateRoot", stateRoot.canonicalPath)
        val process = ChildProcesses.register(startProcess())
        try {
            val lock = ReentrantLock()
            val changed = lock.newCondition()
            val lastProgress = AtomicLong(System.nanoTime())
            val lastProgressLine = AtomicReference<String?>(null)
            val error = StringBuilder()
            val drain = Thread({
                runCatching {
                    process.errorStream.bufferedReader(UTF_8).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            val json = runCatching { JSONObject(line) }.getOrNull()
                            if (json != null && json.optString("stage") == "progress") {
                                lastProgress.set(System.nanoTime())
                                lastProgressLine.set(line)
                                lock.withLock { changed.signalAll() }
                            } else {
                                error.append(line).append('\n')
                            }
                        }
                    }
                }
            }, "workspace-reconcile-stderr").apply { isDaemon = true; start() }
            val exitWatcher = Thread({
                runCatching { process.waitFor() }
                lock.withLock { changed.signalAll() }
            }, "workspace-reconcile-exit").apply { isDaemon = true; start() }
            process.outputStream.bufferedWriter(UTF_8).use { it.write(frame.toString()); it.newLine() }
            var stalled = false
            lock.withLock {
                while (process.isAlive) {
                    val remaining = TimeUnit.SECONDS.toNanos(PROGRESS_STALL_SECONDS) -
                        (System.nanoTime() - lastProgress.get())
                    if (remaining <= 0) { stalled = true; break }
                    changed.awaitNanos(remaining)
                }
            }
            if (stalled) {
                process.destroyForcibly(); process.waitFor()
                val last = lastProgressLine.get()?.let { " after " + it } ?: ""
                throw IllegalStateException(
                    "Windows workspace reconciliation stuck: no progress for $PROGRESS_STALL_SECONDS seconds$last")
            }
            drain.join(2000)
            runCatching { process.inputStream.readBytes() }
            if (process.exitValue() != 0) {
                deniedFailures(error.toString())?.let { denied = it }
                throw IllegalStateException("Windows workspace reconciliation failed: " + error.toString().trim())
            }
        } finally {
            if (process.isAlive) { process.destroyForcibly(); process.waitFor() }
            ChildProcesses.unregister(process)
        }
    }

    override fun run(
        policy: SandboxPolicy,
        argv: List<String>,
        signal: CancelSignal,
        channel: SandboxCardChannel?,
        stillAuthorized: () -> Unit,
    ): SandboxResult {
        synchronized(accessLock) {
            while (reconciling) accessLock.wait()
        }
        if (!policy.fullAccess) {
            for (root in policy.writableRoots) {
                val path = root.canonicalPath
                val failure = denied.entries.firstOrNull { (deniedPath, _) ->
                    val rootPath = File(deniedPath).canonicalPath
                    path.equals(rootPath, ignoreCase = true) ||
                        path.startsWith(rootPath.trimEnd('\\') + "\\", ignoreCase = true)
                }
                if (failure != null) throw WorkspaceCommandRefused("sandbox_write_denied", failure.key, failure.value)
            }
        }
        return sandbox.run(policy, argv, signal, channel, stillAuthorized)
    }

    /** The failed writable roots from the helper's structured prepare line, or null when absent. */
    private fun deniedFailures(stderr: String): Map<String, String>? {
        val line = stderr.lineSequence().lastOrNull { it.isNotBlank() } ?: return null
        val json = runCatching { JSONObject(line) }.getOrNull() ?: return null
        if (json.optString("stage") != "prepare") return null
        val failures = LinkedHashMap<String, String>()
        val rows = json.optJSONArray("denied")
        if (rows != null) for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val path = row.optString("path")
            if (path.isNotBlank()) failures[path] = row.optString("message")
        }
        if (failures.isEmpty()) {
            val path = json.optString("path")
            if (path.isNotBlank()) failures[path] = json.optString("message")
        }
        return failures.ifEmpty { null }
    }

    private val sandbox = SupervisedSandbox(startProcess, SandboxCards::http, SandboxWire::windows)

    private companion object {
        const val PROGRESS_STALL_SECONDS = 15L
    }
}
