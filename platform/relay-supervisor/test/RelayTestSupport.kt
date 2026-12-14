package com.mindtravel.reduction.platform.relaysupervisor

import org.junit.Assert.fail
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class FakeClock(startMillis: Long = 0) : RelayClock {
    @Volatile
    private var now = startMillis

    override fun nowMillis(): Long = now

    @Synchronized
    override fun sleep(millis: Long) {
        now += millis.coerceAtLeast(0)
        Thread.yield()
    }

    @Synchronized
    fun advance(millis: Long) {
        now += millis
    }
}

class FakeHandle(
    override val pid: Long,
    override val startInstant: Instant,
    @Volatile var exitOnTerminate: Boolean = true,
) : ChildHandle {
    @Volatile
    private var alive = true

    @Volatile
    var terminated = false

    @Volatile
    var exitCodeValue: Int? = null

    @Volatile
    var lastErrorLineValue: String? = null

    val awaitTimeouts = CopyOnWriteArrayList<Long>()
    var beforeAwait: () -> Unit = {}

    override val isAlive: Boolean get() = alive

    override fun terminate() {
        terminated = true
        if (exitOnTerminate) alive = false
    }

    override fun awaitExit(timeoutMillis: Long): Boolean {
        beforeAwait()
        awaitTimeouts += timeoutMillis
        return if (exitOnTerminate) !alive else false
    }

    override fun exitCode(): Int? = exitCodeValue

    override fun lastErrorLine(): String? = lastErrorLineValue

    fun killExternally(code: Int? = null, error: String? = null) {
        exitCodeValue = code
        lastErrorLineValue = error
        alive = false
    }
}

class FakeLauncher : RelayLauncher {
    val listenerHandles = CopyOnWriteArrayList<FakeHandle>()
    val tunnelHandles = CopyOnWriteArrayList<FakeHandle>()
    val tunnelSourceAddresses = CopyOnWriteArrayList<String?>()
    private val nextPid = AtomicLong(100)

    override fun start(child: Child, sourceAddress: String?): ChildHandle {
        val pid = nextPid.incrementAndGet()
        val handle = FakeHandle(pid, Instant.ofEpochMilli(pid))
        when (child) {
            Child.Listener -> listenerHandles += handle
            Child.Tunnel -> {
                tunnelHandles += handle
                tunnelSourceAddresses += sourceAddress
            }
        }
        return handle
    }
}

class MutableListenerProbe(
    @Volatile var listening: Boolean = false,
) : ListenerProbe {
    val calls = AtomicInteger()

    override fun isListening(port: Int, ownerPid: Long): Boolean {
        calls.incrementAndGet()
        return listening
    }
}

class MutableSourceAddress(
    @Volatile var address: String?,
) : SourceAddressLookup {
    val calls = AtomicInteger()

    override fun sourceAddress(): String? {
        calls.incrementAndGet()
        return address
    }
}

class MutableIntentSource(
    initial: RelayIntent,
    override val installationDirectory: Path,
) : IntentSource {
    @Volatile
    var intent: RelayIntent = initial

    override fun read(): RelayIntent = intent
}

fun awaitUntil(message: String, timeoutMillis: Long = 5_000, condition: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMillis * 1_000_000
    while (!condition()) {
        if (System.nanoTime() > deadline) fail(message)
        Thread.sleep(5)
    }
}
