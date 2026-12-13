package com.mindtravel.reduction.platform.windows

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.workspace.AuthorizedRoot
import com.mindtravel.reduction.runtime.workspace.SandboxCardChannel
import com.mindtravel.reduction.runtime.workspace.SandboxCards
import com.mindtravel.reduction.runtime.workspace.SandboxPolicy
import com.mindtravel.reduction.runtime.workspace.SandboxResult
import com.mindtravel.reduction.runtime.workspace.SandboxWire
import com.mindtravel.reduction.runtime.workspace.SupervisedSandbox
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
) : WorkspaceSandbox {
    private val stateRoot = File(configDir, "native-workspace")

    override val readsRestricted = false

    override fun commandDirectory(hostDirectory: File): String = hostDirectory.path

    override fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>) {
        val roots = JSONArray(authorized.map { root ->
            JSONObject().put("path", root.path.canonicalPath).put("writable", root.writable)
        })
        val private = JSONArray(protectedRoots.map { it.canonicalPath }.distinct())
        val frame = JSONObject().put("op", "reconcile")
            .put("stateRoot", stateRoot.canonicalPath).put("roots", roots).put("privatePaths", private)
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
    ): SandboxResult = sandbox.run(policy, argv, signal, channel, stillAuthorized)

    private val sandbox = SupervisedSandbox(startProcess, SandboxCards::http, SandboxWire::windows)
}
