package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.workspace.AuthorizedRoot
import com.mindtravel.reduction.runtime.workspace.SandboxCardChannel
import com.mindtravel.reduction.runtime.workspace.SandboxPolicy
import com.mindtravel.reduction.runtime.workspace.SandboxResult
import com.mindtravel.reduction.runtime.workspace.SupervisedSandbox
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandCancelled
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A stopped command keeps what it wrote before the stop. These pin the two moments a stop can
 * become visible: while the authorization is rechecked, and just after the process exited.
 */
class StoppedCommandKeepsOutputTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aCancellationSeenDuringTheAuthorizationCheckKeepsTheOutput() {
        val directory = temporary.newFolder("cancel").apply { mkdirs() }
        val signal = CancelSignal()
        val process = PrefixProcess("before-stop")
        val sandbox = SupervisedSandbox({ process }, null) { _, _, _ -> JSONObject() }
        var checks = 0
        val stillAuthorized = {
            // The first call is the pre-start guard; the second is the in-run recheck.
            checks += 1
            if (checks == 2) signal.cancel()
            signal.ensureActive()
        }
        val policy = SandboxPolicy(cwd = directory, writableRoots = listOf(directory),
            mounts = emptyList(), excluded = emptyList(), scratch = File(directory, ".reduction-tmp"),
            environment = emptyMap(), timeoutMillis = 60_000)
        val result = sandbox.run(policy, listOf("/bin/sh", "-c", "true"), signal, null, stillAuthorized)
        assertTrue("the stop must be reported as a cancellation, not a revoked grant", result.cancelled)
        assertEquals("before-stop", result.stdout)
        assertTrue("the host records when the command first produced output", result.firstOutputAtNanos != null)
        assertTrue(result.processTreeExited)
    }

    @Test fun aCancellationAfterTheCommandFinishedKeepsItsResult() {
        val directory = temporary.newFolder("late-cancel").apply { mkdirs() }
        val signal = CancelSignal()
        val finished = SandboxResult(0, "completed-output", "", false, false, false, true, 1, listOf(1), false)
        val sandbox = object : WorkspaceSandbox {
            override fun commandDirectory(hostDirectory: File) = hostDirectory.path
            override fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>) = Unit
            override fun run(policy: SandboxPolicy, argv: List<String>, signal: CancelSignal,
                             channel: SandboxCardChannel?, stillAuthorized: () -> Unit): SandboxResult {
                signal.cancel()
                return finished
            }
        }
        val runner = WorkspaceProcessRunner(sandbox, {})
        val failure = assertThrows(WorkspaceCommandCancelled::class.java) {
            runner.executeShell("shell", listOf(WorkspaceMountRequest(directory.path, directory, true)),
                emptyList(), directory.path, listOf("/bin/sh", "-c", "true"), emptyMap(), signal, 60,
                null, null, { signal.ensureActive() }, null)
        }
        assertEquals("completed-output", failure.result.stdout)
        assertTrue(failure.result.cancelled)
        assertTrue(failure.result.processTreeExited)
    }

    /** Writes a prefix, then keeps the pipe open until the host stops it, like the supervisor. */
    private class PrefixProcess(private val prefix: String) : Process() {
        private val output = PipedOutputStream()
        private val reader = PipedInputStream(output, 8192)
        private val finished = CountDownLatch(1)
        @Volatile private var code: Int? = null
        @Volatile private var alive = true
        init {
            Thread {
                output.write(prefix.toByteArray(Charsets.UTF_8))
                output.flush()
                finished.await()
                output.close()
            }.apply { isDaemon = true }.start()
        }
        private fun stop() {
            if (code == null) { code = 0; alive = false; finished.countDown() }
        }
        override fun getOutputStream() = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
            override fun close() = stop()
        }
        override fun getInputStream(): InputStream = reader
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int { finished.await(); return code ?: 0 }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = finished.await(timeout, unit)
        override fun exitValue(): Int = code ?: throw IllegalThreadStateException()
        override fun destroy() = stop()
        override fun destroyForcibly(): Process = also { stop() }
        override fun isAlive(): Boolean = alive
        override fun pid(): Long = 4242L
    }
}
