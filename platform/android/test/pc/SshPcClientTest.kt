package com.mindtravel.reduction.platform.android.pc

import com.mindtravel.reduction.runtime.api.pc.PcCommandFailed
import com.mindtravel.reduction.runtime.api.pc.PcCommandResult
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.PcTransportException
import com.mindtravel.reduction.runtime.api.pc.PcTransportPhase
import com.mindtravel.reduction.platform.android.pc.HostPins
import com.mindtravel.reduction.platform.android.pc.PinnedHostKeyRepository
import com.mindtravel.reduction.platform.android.pc.SshPcClient

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ControlledSession
import com.jcraft.jsch.Session
import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SshPcClientTest {
    @get:Rule val temporary = TemporaryFolder()
    private val profile = PcProfile("fixture.invalid", 22, "fixture")
    private val key = ByteBuffer.allocate(51).putInt(11).put("ssh-ed25519".toByteArray()).putInt(32).put(ByteArray(32) { 7 }).array()
    private val fingerprint = PinnedHostKeyRepository.fingerprint(key)

    private fun client(factory: (PcProfile, String?, CancelSignal?) -> Session): SshPcClient {
        val pins = HostPins(temporary.newFolder())
        pins.recordVerified(profile, null, fingerprint, key)
        pins.recordVerified(profile.copy(host = "other.invalid"), null, fingerprint, key)
        return SshPcClient(pins, factory) { "fixture-public-key" }
    }

    private fun execute(client: SshPcClient, signal: CancelSignal? = null, target: PcProfile = profile) =
        client.executePinned(target, fingerprint, "fixture-command", byteArrayOf(), signal)

    private fun failure(future: Future<*>): Throwable =
        try { future.get(1, TimeUnit.SECONDS); throw AssertionError("Expected failure") }
        catch (error: java.util.concurrent.ExecutionException) { requireNotNull(error.cause) }

    @Test fun zeroExitPreservesBothStreamsAndReusesTheSession() {
        val starts = AtomicInteger()
        val session = ControlledSession { ControlledChannel("body", "warning", 0) }
        val client = client { _, _, _ -> starts.incrementAndGet(); session }
        try {
            val first = execute(client)
            assertEquals(PcCommandResult(0, "body", "warning"), first)
            assertEquals("body", first.successOutput())
            val second = execute(client)
            assertEquals(first, second)
            assertEquals(1, starts.get())
            assertEquals(2, session.opened.get())
            record("first-success", listOf("ST01" to "Connecting", "ST02" to "Running", "ST04" to "Succeeded"),
                JSONObject().put("exitCode", first.exitCode).put("stdout", first.stdout).put("stderr", first.stderr).put("factoryCalls", starts.get()))
            record("reuse-success", listOf("ST03" to "Running", "ST04" to "Succeeded"),
                JSONObject().put("factoryCalls", starts.get()).put("channels", session.opened.get()))
        } finally { client.close() }
    }

    @Test fun nonzeroExitWithJsonBodyCannotBecomeSuccessfulProtocolText() {
        val session = ControlledSession { ControlledChannel("{\"ok\":true}", "curl: failed", 7) }
        val client = client { _, _, _ -> session }
        try {
            val result = execute(client)
            assertEquals(7, result.exitCode)
            assertEquals("{\"ok\":true}", result.stdout)
            assertEquals("curl: failed", result.stderr)
            assertEquals(result, assertThrows(PcCommandFailed::class.java) { result.successOutput() }.result)
            val error = assertThrows(PcCommandFailed::class.java) {
                client.sendToPinnedHost(profile, fingerprint, "fixture-command", byteArrayOf())
            }
            assertEquals(result, error.result)
            assertTrue(client.isConnected())
            record("nonzero", listOf("ST01" to "Connecting", "ST02" to "Running", "ST05" to "CommandFailed"),
                JSONObject().put("exitCode", result.exitCode).put("stdout", result.stdout).put("stderr", result.stderr))
        } finally { client.close() }
    }

    @Test fun absentExitStatusIsAnUnknownOutcome() {
        val client = client { _, _, _ -> ControlledSession { ControlledChannel("partial", "", -1) } }
        try {
            val error = assertThrows(PcTransportException::class.java) { execute(client) }
            assertEquals(PcTransportPhase.EXIT_STATUS, error.phase)
            assertTrue(error.mayHaveExecuted)
            record("missing-status", listOf("ST01" to "Connecting", "ST02" to "Running", "ST06" to "Unknown"),
                JSONObject().put("phase", error.phase.name).put("mayHaveExecuted", error.mayHaveExecuted))
        } finally { client.close() }
    }

    @Test fun rotatedTrustCannotReuseThePreviouslyVerifiedSession() {
        val pins = HostPins(temporary.newFolder())
        pins.recordVerified(profile, null, fingerprint, key)
        val rotated = key.copyOf().also { it[it.lastIndex] = 8 }
        val nextPin = PinnedHostKeyRepository.fingerprint(rotated)
        val old = ControlledSession { ControlledChannel("old") }
        val fresh = ControlledSession { ControlledChannel("new") }
        val calls = AtomicInteger()
        val client = SshPcClient(pins, { _, _, _ -> if (calls.getAndIncrement() == 0) old else fresh }) { "fixture-public-key" }
        try {
            assertEquals("old", execute(client).stdout)
            pins.recordVerified(profile, fingerprint, nextPin, rotated)
            assertEquals("new", client.executePinned(profile, nextPin, "fixture-command", byteArrayOf()).stdout)
            assertEquals(2, calls.get())
            assertTrue(old.disconnected.get() > 0)
        } finally { client.close() }
    }

    @Test fun oneChannelFailureDoesNotDisconnectAHealthySession() {
        val calls = AtomicInteger()
        val session = ControlledSession { if (calls.getAndIncrement() == 0) ControlledChannel(failRead = true) else ControlledChannel("next") }
        val client = client { _, _, _ -> session }
        try {
            val error = assertThrows(PcTransportException::class.java) { execute(client) }
            assertEquals(PcTransportPhase.CHANNEL, error.phase)
            assertTrue(error.mayHaveExecuted)
            assertTrue(client.isConnected())
            assertEquals("next", execute(client).stdout)
            assertEquals(0, session.disconnected.get())
        } finally { client.close() }
    }

    @Test fun blockedReadDoesNotHoldTheSessionLock() {
        val gate = CountDownLatch(1)
        val slow = ControlledChannel("slow", "", 0, gate)
        val count = AtomicInteger()
        val session = ControlledSession { if (count.getAndIncrement() == 0) slow else ControlledChannel("fast") }
        val client = client { _, _, _ -> session }
        val pool = Executors.newFixedThreadPool(3)
        try {
            client.connect(profile)
            val waiting = pool.submit<PcCommandResult> { execute(client) }
            assertTrue(slow.reading.await(1, TimeUnit.SECONDS))
            assertTrue(pool.submit<Boolean> { client.isConnectedTo(profile) }.get(1, TimeUnit.SECONDS))
            assertEquals("fast", pool.submit<PcCommandResult> { execute(client) }.get(1, TimeUnit.SECONDS).stdout)
            gate.countDown()
            assertEquals("slow", waiting.get(1, TimeUnit.SECONDS).stdout)
        } finally { gate.countDown(); pool.shutdownNow(); pool.awaitTermination(2, TimeUnit.SECONDS); client.close() }
    }

    @Test fun cancellationWhileWaitingForAnotherHandshakeStartsNoWork() {
        val connecting = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val starts = AtomicInteger()
        val session = ControlledSession { ControlledChannel("ready") }
        val client = client { _, _, _ ->
            starts.incrementAndGet(); connecting.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
            session
        }
        val pool = Executors.newFixedThreadPool(2)
        val signal = CancelSignal()
        try {
            val first = pool.submit { client.connect(profile) }
            assertTrue(connecting.await(1, TimeUnit.SECONDS))
            val queued = pool.submit<PcCommandResult> { execute(client, signal) }
            signal.cancel()
            assertTrue(failure(queued) is CancellationException)
            assertEquals(1, starts.get())
            assertEquals(0, session.opened.get())
            record("cancel-wait", listOf("ST07" to "Cancelled"), JSONObject().put("factoryCalls", starts.get()).put("channels", session.opened.get()))
            finish.countDown()
            first.get(1, TimeUnit.SECONDS)
        } finally { finish.countDown(); pool.shutdownNow(); pool.awaitTermination(2, TimeUnit.SECONDS); client.close() }
    }

    @Test fun cancellationDuringHandshakeDisconnectsTheCandidate() {
        val connecting = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val candidate = ControlledSession { ControlledChannel() }
        val client = client { _, _, signal ->
            val hook = signal?.onCancel { candidate.disconnect(); finish.countDown() }
            try {
                connecting.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                signal?.ensureActive()
                candidate
            } finally { hook?.close() }
        }
        val signal = CancelSignal()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val request = pool.submit { client.connect(profile, signal) }
            assertTrue(connecting.await(1, TimeUnit.SECONDS))
            signal.cancel()
            assertTrue(failure(request) is CancellationException)
            assertFalse(client.isConnected())
            assertTrue(candidate.disconnected.get() > 0)
            record("cancel-connect", listOf("ST01" to "Connecting", "ST08" to "Cancelled"),
                JSONObject().put("disconnected", candidate.disconnected.get()).put("connected", client.isConnected()))
        } finally { finish.countDown(); pool.shutdownNow(); pool.awaitTermination(2, TimeUnit.SECONDS); client.close() }
    }

    @Test fun cancellingOneChannelKeepsTheConnectionUsable() {
        val gate = CountDownLatch(1)
        val slow = ControlledChannel("slow", "", 0, gate)
        val opened = AtomicInteger()
        val session = ControlledSession { if (opened.getAndIncrement() == 0) slow else ControlledChannel("next") }
        val client = client { _, _, _ -> session }
        val signal = CancelSignal()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val request = pool.submit<PcCommandResult> { execute(client, signal) }
            assertTrue(slow.reading.await(1, TimeUnit.SECONDS))
            signal.cancel()
            assertTrue(failure(request) is CancellationException)
            assertTrue(slow.disconnected.get() > 0)
            assertTrue(client.isConnected())
            assertEquals("next", execute(client).stdout)
            record("cancel-read", listOf("ST01" to "Connecting", "ST02" to "Running", "ST09" to "Cancelled"),
                JSONObject().put("channelDisconnected", slow.disconnected.get()).put("sessionConnected", client.isConnected()))
        } finally { gate.countDown(); pool.shutdownNow(); pool.awaitTermination(2, TimeUnit.SECONDS); client.close() }
    }

    @Test fun closeRejectsALateConnectionWithoutWaitingForIt() {
        val connecting = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val candidate = ControlledSession { ControlledChannel() }
        val client = client { _, _, _ -> connecting.countDown(); check(finish.await(5, TimeUnit.SECONDS)); candidate }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val request = pool.submit { client.connect(profile) }
            assertTrue(connecting.await(1, TimeUnit.SECONDS))
            pool.submit { client.close() }.get(1, TimeUnit.SECONDS)
            finish.countDown()
            val error = failure(request)
            assertTrue(error is PcTransportException && error.phase == PcTransportPhase.CONNECTION_CHANGED)
            assertFalse(client.isConnected())
            assertTrue(candidate.disconnected.get() > 0)
            record("late-connect", listOf("ST01" to "Connecting", "ST13" to "Invalidated"),
                JSONObject().put("disconnected", candidate.disconnected.get()).put("connected", client.isConnected()))
        } finally { finish.countDown(); pool.shutdownNow(); pool.awaitTermination(2, TimeUnit.SECONDS); client.close() }
    }

    @Test fun lateOldFailureCannotDisconnectAReplacementSession() {
        val gate = CountDownLatch(1)
        val oldChannel = ControlledChannel("old", "", 0, gate, ignoreDisconnect = true, failRead = true)
        val old = ControlledSession { oldChannel }
        val fresh = ControlledSession { ControlledChannel("new") }
        val other = profile.copy(host = "other.invalid")
        val client = client { target, _, _ -> if (target == profile) old else fresh }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val request = pool.submit<PcCommandResult> { execute(client) }
            assertTrue(oldChannel.reading.await(1, TimeUnit.SECONDS))
            pool.submit { client.connect(other) }.get(1, TimeUnit.SECONDS)
            gate.countDown()
            val error = failure(request)
            assertTrue(error is PcTransportException && error.phase == PcTransportPhase.CONNECTION_CHANGED)
            assertTrue(client.isConnectedTo(other))
            assertEquals("new", execute(client, target = other).stdout)
            assertEquals(0, fresh.disconnected.get())
            record("replace-during-read", listOf("ST01" to "Connecting", "ST02" to "Running", "ST10" to "Invalidated"),
                JSONObject().put("newSessionDisconnected", fresh.disconnected.get()).put("newOutput", "new"))
        } finally { gate.countDown(); pool.shutdownNow(); pool.awaitTermination(2, TimeUnit.SECONDS); client.close() }
    }

    @Test fun connectionFailureRetainsItsCauseAndPrecancelledWorkNeverStarts() {
        val cause = IOException("fixture connection refused")
        val count = AtomicInteger()
        val client = client { _, _, _ -> count.incrementAndGet(); throw cause }
        try {
            val error = assertThrows(PcTransportException::class.java) { execute(client) }
            assertEquals(PcTransportPhase.CONNECT, error.phase)
            assertFalse(error.mayHaveExecuted)
            assertSame(cause, error.cause)
            assertFalse(client.isConnected())
            record("connect-failed", listOf("ST01" to "Connecting", "ST11" to "ConnectFailed"),
                JSONObject().put("phase", error.phase.name).put("connected", client.isConnected()))
            val signal = CancelSignal().apply { cancel() }
            assertThrows(CancellationException::class.java) { execute(client, signal) }
            assertEquals(1, count.get())
            record("pre-cancelled", listOf("ST12" to "Cancelled"), JSONObject().put("newFactoryCalls", count.get() - 1))
        } finally { client.close() }
    }

    @Test fun closeRejectsAnOtherwiseSuccessfulLateReply() {
        val gate = CountDownLatch(1)
        val channel = ControlledChannel("stale-success", "", 0, gate, ignoreDisconnect = true)
        val session = ControlledSession { channel }
        val client = client { _, _, _ -> session }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val request = pool.submit<PcCommandResult> { execute(client) }
            assertTrue(channel.reading.await(1, TimeUnit.SECONDS))
            pool.submit { client.close() }.get(1, TimeUnit.SECONDS)
            gate.countDown()
            val error = failure(request)
            assertTrue(error is PcTransportException && error.phase == PcTransportPhase.CONNECTION_CHANGED)
            assertTrue((error as PcTransportException).mayHaveExecuted)
            assertFalse(client.isConnected())
            record("close-during-read", listOf("ST01" to "Connecting", "ST02" to "Running", "ST10" to "Invalidated"),
                JSONObject().put("phase", error.phase.name).put("sessionDisconnected", session.disconnected.get()))
        } finally { gate.countDown(); pool.shutdownNow(); pool.awaitTermination(2, TimeUnit.SECONDS); client.close() }
    }

    @Test fun receivePinnedStreamsRawBytesAndAppendsAtAResumeOffset() {
        val payload = ByteArray(150_000) { (it * 37 + 9).toByte() }
        val extra = ByteArray(50_000) { (it * 11 + 2).toByte() }
        val queue = ArrayDeque<ChannelExec>().apply {
            add(ControlledChannel(payload = payload))
            add(ControlledChannel(payload = extra))
        }
        val session = ControlledSession { queue.removeFirst() }
        val client = client { _, _, _ -> session }
        try {
            val first = temporary.newFile("download.bin")
            assertEquals(0, client.receivePinned(profile, fingerprint, "fixture-command", first).exitCode)
            assertArrayEquals(payload, first.readBytes())
            val resumed = File(temporary.root, "resumed.bin").apply { writeBytes(payload) }
            assertEquals(0, client.receivePinned(profile, fingerprint, "fixture-command",
                resumed, append = true).exitCode)
            assertArrayEquals(payload + extra, resumed.readBytes())
        } finally { client.close() }
    }

    private class ControlledChannel(
        private val output: String = "ok",
        private val error: String = "",
        private val status: Int = 0,
        private val gate: CountDownLatch? = null,
        private val ignoreDisconnect: Boolean = false,
        private val failRead: Boolean = false,
        private val payload: ByteArray? = null
    ) : ChannelExec() {
        val reading = CountDownLatch(1)
        val disconnected = AtomicInteger()
        private var errorSink: OutputStream? = null
        private val ended = AtomicBoolean()
        override fun setCommand(command: String) = Unit
        override fun setInputStream(input: InputStream) = Unit
        override fun setErrStream(output: OutputStream) { errorSink = output }
        override fun connect(timeout: Int) { errorSink?.write(error.toByteArray()) }
        override fun isClosed() = ended.get() || disconnected.get() > 0
        override fun getExitStatus() = if (ended.get()) status else -1
        override fun disconnect() {
            disconnected.incrementAndGet()
            if (!ignoreDisconnect) gate?.countDown()
        }
        override fun getInputStream(): InputStream {
            val source = ByteArrayInputStream(payload ?: output.toByteArray())
            return object : InputStream() {
                override fun read(): Int {
                    reading.countDown()
                    if (gate != null) check(gate.await(5, TimeUnit.SECONDS))
                    if (failRead || (!ignoreDisconnect && disconnected.get() > 0)) throw IOException("fixture channel ended")
                    return source.read().also { if (it == -1) ended.set(true) }
                }
            }
        }
    }

    companion object {
        private val scenarios = CopyOnWriteArrayList<JSONObject>()
        private fun record(id: String, edges: List<Pair<String, String>>, evidence: JSONObject) {
            scenarios += JSONObject().put("id", id).put("records", JSONArray(edges.map { (event, state) ->
                JSONObject().put("event", event).put("state", state).put("evidence", evidence)
            }))
        }
        @JvmStatic @AfterClass fun writeObservedTransitions() {
            val file = File(requireNotNull(System.getProperty("reduction.sshTransportEvidence", "build/reports/ssh-transport/observed.json")))
            file.parentFile?.mkdirs()
            file.writeText(JSONObject().put("schema", 1).put("producer", "SshPcClientTest")
                .put("scenarios", JSONArray(scenarios)).toString(2))
        }
    }
}

