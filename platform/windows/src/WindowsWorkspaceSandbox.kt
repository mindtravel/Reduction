package com.mindtravel.reduction.platform.windows

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.workspace.AuthorizedRoot
import com.mindtravel.reduction.runtime.workspace.SandboxCardChannel
import com.mindtravel.reduction.runtime.workspace.SandboxCards
import com.mindtravel.reduction.runtime.workspace.SandboxPolicy
import com.mindtravel.reduction.runtime.workspace.SandboxResult
import com.mindtravel.reduction.runtime.workspace.SandboxWire
import com.mindtravel.reduction.runtime.workspace.SupervisedSandbox
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandRefused
import com.mindtravel.reduction.runtime.workspace.WorkspaceDraftRegistrar
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.TimeUnit

/**
 * The Windows sandbox: one stable capability SID per real path, inheritable grants applied once
 * by [reconcile], and a restricted token per command that carries only this command's writable
 * SIDs. Reads and the network are the signed-in user's. The native helper owns all of it; the
 * host only sends the policy and reads the command's exit code.
 */
class WindowsWorkspaceSandbox(
    private val startProcess: () -> Process,
    configDir: File,
) : WorkspaceSandbox, WorkspaceDraftRegistrar {
    private val stateRoot = File(configDir, "native-workspace")

    /**
     * Writable roots whose registration write check failed, with the reason recorded then. This is
     * the only copy: the host never keeps one. [run] refuses such a root before it starts anything;
     * the next successful [reconcile] clears the map.
     */
    @Volatile private var denied: Map<String, String> = emptyMap()

    override val readsRestricted = false

    override fun commandDirectory(hostDirectory: File): String = hostDirectory.path

    @Synchronized override fun registerDraft(directory: File) {
        applyAccess(JSONObject().put("op", "register-draft").put("cwd", directory.canonicalPath))
    }

    @Synchronized override fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>) {
        val roots = JSONArray(authorized.map { root ->
            JSONObject().put("path", root.path.canonicalPath).put("writable", root.writable)
                .put("draftParent", root.draftParent)
        })
        val private = JSONArray(protectedRoots.map { it.canonicalPath }.distinct())
        applyAccess(JSONObject().put("op", "reconcile").put("roots", roots).put("privatePaths", private))
        denied = emptyMap()
    }

    private fun applyAccess(frame: JSONObject) {
        frame.put("stateRoot", stateRoot.canonicalPath)
        val process = startProcess()
        try {
            val error = StringBuilder()
            val drain = Thread({
                runCatching { process.errorStream.bufferedReader(UTF_8).use { it.readText() } }
                    .onSuccess { error.append(it) }
            }, "workspace-reconcile-stderr").apply { isDaemon = true; start() }
            process.outputStream.bufferedWriter(UTF_8).use { it.write(frame.toString()); it.newLine() }
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly(); process.waitFor()
                throw IllegalStateException("Windows workspace reconciliation timed out")
            }
            drain.join(2000)
            runCatching { process.inputStream.readBytes() }
            if (process.exitValue() != 0) {
                if (frame.getString("op") == "reconcile") deniedFailures(error.toString())?.let { denied = it }
                throw IllegalStateException("Windows workspace reconciliation failed: " + error.toString().trim())
            }
        } finally {
            if (process.isAlive) { process.destroyForcibly(); process.waitFor() }
        }
    }

    override fun run(
        policy: SandboxPolicy,
        argv: List<String>,
        signal: CancelSignal,
        channel: SandboxCardChannel?,
        stillAuthorized: () -> Unit,
    ): SandboxResult {
        for (root in policy.writableRoots) {
            val path = root.canonicalPath
            val reason = denied.entries.firstOrNull { it.key.equals(path, ignoreCase = true) }?.value
            if (reason != null) throw WorkspaceCommandRefused("sandbox_write_denied", path, reason)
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
}
