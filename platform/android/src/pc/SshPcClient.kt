package com.mindtravel.reduction.platform.android.pc

import com.mindtravel.reduction.runtime.api.pc.PcCommandResult
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.PcTransportException
import com.mindtravel.reduction.runtime.api.pc.PcTransportPhase

import android.content.Context
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.logging.diagnostics.Logs
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDateTime
import java.util.Base64
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

class SshPcClient internal constructor(
    private val hostKeys: HostPins,
    private val sessionFactory: (PcProfile, String?, CancelSignal?) -> Session,
    private val publicKeySource: () -> String
) : PcGateway {
    constructor(context: Context) : this(HostPins(File(context.filesDir, "ssh")), SshKeyStore(context))
    private constructor(pins: HostPins, keys: SshKeyStore) : this(pins, { profile, supplied, cancellation ->
        cancellation?.ensureActive()
        val key = keys.ensure()
        val jsch = JSch().apply { addIdentity("Reduction", key.privateKey, null as ByteArray?, null as ByteArray?) }
        verifySshSession(jsch, pins, profile, supplied, cancellation)
    }, keys::publicKey)

    override val requiresPairedHostKey = true
    private data class Lease(val session: Session, val profile: PcProfile, val generation: Long, val hostKey: String)
    private val lock = Any()
    private val connectionLock = ReentrantLock()
    private var generation = 0L
    private var desiredProfile: PcProfile? = null
    private var session: Lease? = null
    private var connecting: CancelSignal? = null
    private val watchLock = Any()
    private var watchSession: Session? = null
    private var watchChannel: ChannelExec? = null
    private var watchThread: Thread? = null
    private var watchSignal: CancelSignal? = null

    override fun connect(profile: PcProfile) { sessionFor(profile, null) }
    override fun connect(profile: PcProfile, cancellation: CancelSignal) { sessionFor(profile, cancellation) }
    override fun isConnected(): Boolean = synchronized(lock) { session?.session?.isConnected == true }
    override fun isConnectedTo(profile: PcProfile): Boolean = synchronized(lock) {
        session?.let { it.profile == profile && it.session.isConnected } == true
    }
    // An unconfigured startup has no SSH trust identity to inspect.
    override fun pairedHostKey(profile: PcProfile): String? =
        if (profile.host.isBlank()) null else hostKeys.stored(profile)
    override fun publicKey(): String = publicKeySource()

    override fun executePinned(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                               cancellation: CancelSignal?): PcCommandResult {
        cancellation?.ensureActive()
        if (hostKeys.stored(profile) != hostKey) throw changed(false)
        val result = execute(profile, command, input, cancellation)
        if (hostKeys.stored(profile) != hostKey) throw changed(true)
        return result
    }
    override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                  cancellation: CancelSignal?): String =
        executePinned(profile, hostKey, command, input, cancellation).successOutput()
    override fun exec(profile: PcProfile, command: String): String =
        execute(profile, command, null, null).successOutput()
    override fun send(profile: PcProfile, command: String, input: ByteArray): String =
        execute(profile, command, input, null).successOutput()
    override fun send(profile: PcProfile, command: String, input: ByteArray, cancellation: CancelSignal): String =
        execute(profile, command, input, cancellation).successOutput()

    override fun info(profile: PcProfile): PcInfo {
        val current = sessionFor(profile, null)
        if (profile.syncOnly) return PcInfo(hostname = profile.host, user = profile.user,
            os = "Reduction 公网同步中转", time = LocalDateTime.now().toString(), hostKey = hostKeys.stored(profile).orEmpty())
        val hostname = run(current, "hostname", null, null).successOutput().trim()
        val user = run(current, "whoami", null, null).successOutput().trim()
        val windows = run(current, "ver", null, null)
        val os = if (windows.exitCode == 0 && windows.stdout.isNotBlank()) windows.stdout.trim()
            else run(current, "uname -a", null, null).successOutput().trim()
        return PcInfo(hostname = hostname, os = os, user = user, time = LocalDateTime.now().toString(),
            hostKey = hostKeys.stored(profile).orEmpty())
    }

    private fun execute(profile: PcProfile, command: String, input: ByteArray?, cancellation: CancelSignal?): PcCommandResult {
        if (command.isBlank()) throw ApiException("命令为空")
        cancellation?.ensureActive()
        return run(sessionFor(profile, cancellation), command, input, cancellation)
    }

    private fun selectProfile(profile: PcProfile): Long {
        val retired = synchronized(lock) {
            if (desiredProfile == profile) return generation
            generation++
            desiredProfile = profile
            val old = session
            val pending = connecting
            session = null
            connecting = null
            Triple(generation, old, pending)
        }
        retired.third?.cancel()
        retired.second?.session?.disconnect()
        return retired.first
    }

    private fun checkGeneration(profile: PcProfile, expected: Long) {
        if (synchronized(lock) { generation != expected || desiredProfile != profile }) throw changed(false)
    }

    private fun activeSession(profile: PcProfile, expected: Long): Lease? {
        val trusted = hostKeys.stored(profile)
        return synchronized(lock) {
            if (generation != expected || desiredProfile != profile) throw changed(false)
            session?.takeIf { it.session.isConnected && it.hostKey == trusted }
        }
    }

    private fun sessionFor(profile: PcProfile, cancellation: CancelSignal?): Lease {
        cancellation?.ensureActive()
        val expected = selectProfile(profile)
        activeSession(profile, expected)?.let { return it }
        try {
            while (!connectionLock.tryLock(50, TimeUnit.MILLISECONDS)) {
                cancellation?.ensureActive()
                checkGeneration(profile, expected)
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("SSH 连接等待已取消").apply { initCause(interrupted) }
        }
        try {
            cancellation?.ensureActive()
            checkGeneration(profile, expected)
            activeSession(profile, expected)?.let { return it }
            val handshake = CancelSignal()
            val old = synchronized(lock) {
                checkGeneration(profile, expected)
                connecting = handshake
                session.also { session = null }
            }
            old?.session?.disconnect()
            val subscription = cancellation?.onCancel(handshake::cancel)
            var candidate: Session? = null
            var published = false
            try {
                handshake.ensureActive()
                val trusted = requireNotNull(hostKeys.stored(profile)) { "尚未核对该 SSH 主机" }
                val fresh = sessionFactory(profile, null, handshake)
                candidate = fresh
                cancellation?.ensureActive()
                checkGeneration(profile, expected)
                handshake.ensureActive()
                if (hostKeys.stored(profile) != trusted) throw changed(false)
                check(fresh.isConnected) { "SSH 握手结束但连接不可用" }
                return synchronized(lock) {
                    checkGeneration(profile, expected)
                    cancellation?.ensureActive()
                    handshake.ensureActive()
                    Lease(fresh, profile, expected, trusted).also {
                        session = it
                        connecting = null
                        published = true
                    }
                }
            } catch (error: Throwable) {
                cancellation?.ensureActive()
                checkGeneration(profile, expected)
                if (error is CancellationException || error is PcTransportException) throw error
                throw PcTransportException(PcTransportPhase.CONNECT, false,
                    "连接电脑失败：" + (error.message ?: error.javaClass.simpleName), error)
            } finally {
                subscription?.close()
                synchronized(lock) { if (connecting === handshake) connecting = null }
                if (!published) candidate?.disconnect()
            }
        } finally { connectionLock.unlock() }
    }

    private fun checkLease(lease: Lease, mayHaveExecuted: Boolean) {
        if (synchronized(lock) { session !== lease || generation != lease.generation || desiredProfile != lease.profile })
            throw changed(mayHaveExecuted)
        if (hostKeys.stored(lease.profile) != lease.hostKey) throw changed(mayHaveExecuted)
        if (!lease.session.isConnected) throw PcTransportException(PcTransportPhase.CHANNEL, mayHaveExecuted, "SSH 连接已断开")
    }

    private fun run(lease: Lease, command: String, stdin: ByteArray?, cancellation: CancelSignal?): PcCommandResult {
        var channel: ChannelExec? = null
        var subscription: AutoCloseable? = null
        var mayHaveExecuted = false
        try {
            cancellation?.ensureActive()
            checkLease(lease, false)
            val executing = lease.session.openChannel("exec") as ChannelExec
            channel = executing
            val error = ByteArrayOutputStream()
            executing.setErrStream(error)
            executing.setCommand(command)
            if (stdin != null) executing.setInputStream(ByteArrayInputStream(stdin))
            val input = executing.inputStream
            subscription = cancellation?.onCancel { executing.disconnect() }
            cancellation?.ensureActive()
            checkLease(lease, false)
            mayHaveExecuted = true
            executing.connect(10_000)
            cancellation?.ensureActive()
            checkLease(lease, true)
            val output = input.bufferedReader(Charsets.UTF_8).use { it.readText() }
            while (!executing.isClosed) {
                cancellation?.ensureActive()
                checkLease(lease, true)
                Thread.sleep(10)
            }
            cancellation?.ensureActive()
            checkLease(lease, true)
            val exit = executing.exitStatus
            if (exit < 0) throw PcTransportException(PcTransportPhase.EXIT_STATUS, true, "SSH 命令未返回退出状态，执行结果待核对")
            return PcCommandResult(exit, output, error.toString(Charsets.UTF_8.name()))
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("SSH 请求已取消").apply { initCause(interrupted) }
        } catch (error: Throwable) {
            cancellation?.ensureActive()
            if (error is CancellationException) throw error
            checkLease(lease, mayHaveExecuted)
            if (error is PcTransportException) throw error
            throw PcTransportException(PcTransportPhase.CHANNEL, mayHaveExecuted,
                "SSH 请求未完成：" + (error.message ?: error.javaClass.simpleName), error)
        } finally {
            subscription?.close()
            runCatching { channel?.disconnect() }
            if (!lease.session.isConnected) synchronized(lock) {
                if (session === lease) { session = null; generation++ }
            }
        }
    }

    override fun restoreHostKey(profile: PcProfile, key: String?) {
        hostKeys.restore(profile, key)
    }

    override fun confirmHostKey(profile: PcProfile, expected: String) {
        val epoch = selectProfile(profile)
        connectionLock.lock()
        try {
            checkGeneration(profile, epoch)
            val handshake = CancelSignal()
            synchronized(lock) { connecting = handshake }
            try {
                val verified = sessionFactory(profile, expected, handshake)
                try { checkGeneration(profile, epoch); handshake.ensureActive() }
                finally { verified.disconnect() }
                val old = synchronized(lock) {
                    checkGeneration(profile, epoch)
                    generation++
                    session.also { session = null }
                }
                old?.session?.disconnect()
                stopWatch()
            } finally { synchronized(lock) { if (connecting === handshake) connecting = null } }
        } finally { connectionLock.unlock() }
    }

    override fun close() {
        val retired = synchronized(lock) {
            generation++
            desiredProfile = null
            val old = session
            val pending = connecting
            session = null
            connecting = null
            old to pending
        }
        retired.second?.cancel()
        runCatching { retired.first?.session?.disconnect() }
        stopWatch()
    }

    private fun changed(mayHaveExecuted: Boolean) = PcTransportException(
        PcTransportPhase.CONNECTION_CHANGED, mayHaveExecuted, "SSH 连接已关闭或被替换，旧请求结果已废弃")

    override fun watchUpdates(profile: PcProfile, manifestUrl: String, onLine: (String) -> Unit): AutoCloseable {
        if (manifestUrl.isBlank()) throw ApiException("更新地址为空")
        val epoch = selectProfile(profile)
        stopWatch()
        val signal = CancelSignal()
        synchronized(watchLock) { watchSignal = signal }
        var fresh: Session? = null
        var subscription: AutoCloseable? = null
        try {
            signal.ensureActive()
            val current = sessionFactory(profile, null, signal)
            fresh = current
            val listening = signal.onCancel { current.disconnect() }
            subscription = listening
            signal.ensureActive()
            checkGeneration(profile, epoch)
            val channel = current.openChannel("exec") as ChannelExec
            channel.setCommand(watchCommand(manifestUrl))
            channel.setErrStream(ByteArrayOutputStream())
            val input = channel.inputStream
            channel.connect(10_000)
            signal.ensureActive()
            checkGeneration(profile, epoch)
            val thread = Thread({
                try {
                    input.bufferedReader().use { reader ->
                        while (true) {
                            signal.ensureActive()
                            val line = reader.readLine() ?: break
                            if (line.isNotBlank() && synchronized(watchLock) { watchSession === current }) onLine(line.trim())
                        }
                    }
                } catch (error: Throwable) {
                    if (!signal.isCancelled) Logs.add("PC update watcher stopped: " + error.message)
                } finally {
                    listening.close()
                    synchronized(watchLock) {
                        if (watchSession === current) {
                            watchSession = null
                            watchChannel = null
                            watchThread = null
                            watchSignal = null
                        }
                    }
                    runCatching { channel.disconnect() }
                    runCatching { current.disconnect() }
                }
            }, "reduction-update-watch").apply { isDaemon = true }
            synchronized(watchLock) {
                signal.ensureActive()
                checkGeneration(profile, epoch)
                check(watchSignal === signal) { "更新监听已被替换" }
                watchSession = current
                watchChannel = channel
                watchThread = thread
            }
            thread.start()
            return AutoCloseable { stopWatch(current) }
        } catch (error: Throwable) {
            subscription?.close()
            runCatching { fresh?.disconnect() }
            synchronized(watchLock) { if (watchSignal === signal) watchSignal = null }
            if (error is CancellationException || error is PcTransportException) throw error
            throw PcTransportException(PcTransportPhase.CONNECT, false,
                "更新监听失败：" + (error.message ?: error.javaClass.simpleName), error)
        }
    }

    private fun stopWatch(expected: Session? = null) {
        val retired = synchronized(watchLock) {
            if (expected != null && watchSession !== expected) return
            val previous = Triple(watchSession, watchChannel, watchThread)
            val signal = watchSignal
            watchSession = null
            watchChannel = null
            watchThread = null
            watchSignal = null
            previous to signal
        }
        retired.second?.cancel()
        runCatching { retired.first.second?.disconnect() }
        runCatching { retired.first.first?.disconnect() }
        retired.first.third?.interrupt()
    }

    private fun watchCommand(manifestUrl: String): String {
        val script = """
last=""
while :; do
  n=${'$'}(curl -fsS --max-time 10 "$manifestUrl" 2>/dev/null | sed -n 's/.*"versionCode"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p' | head -n1)
  if [ -n "${'$'}n" ] && [ "${'$'}n" != "${'$'}last" ]; then
    if [ -n "${'$'}last" ]; then echo "UPDATE ${'$'}n"; fi
    last="${'$'}n"
  fi
  sleep 60
done
""".trimIndent()
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_8))
        return "echo $encoded | base64 -d | sh"
    }

}
