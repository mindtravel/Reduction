package com.mindtravel.reduction.platform.android.feature.sync

import com.mindtravel.reduction.platform.android.sync.AccountComputerGateway
import android.content.SharedPreferences
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.standard.settings.account.AccountDeviceClient
import com.mindtravel.reduction.plugin.standard.settings.account.AccountResponse
import com.mindtravel.reduction.plugin.standard.settings.account.AccountSessionStore
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AccountComputerGatewayLifecycleTest {
    private class MemorySession : AccountSessionStore {
        @Volatile var value: String? = session(OWNER)
        @Volatile var beforeLoad: (() -> Unit)? = null
        override fun load(): String? { beforeLoad?.invoke(); return value }
        override fun save(value: String) { this.value = value }
        override fun clear() { value = null }
    }

    private class Fixture : AutoCloseable {
        val store = MemorySession()
        val requests = AtomicInteger()
        val signals = CopyOnWriteArrayList<CancelSignal>()
        val executor = Executors.newFixedThreadPool(2)
        @Volatile var transport: (CancelSignal?) -> AccountResponse = { reply() }
        val account = AccountDeviceClient("android", store, { route, packet, _, signal ->
            assertEquals("sync/health", route); assertNull(packet)
            requests.incrementAndGet(); signal?.let(signals::add)
            transport(signal)
        }, { 0L })
        val sshClosed = AtomicInteger()
        val ssh = object : PcGateway {
            override fun isConnected() = false
            override fun connect(profile: PcProfile) = Unit
            override fun info(profile: PcProfile) = PcInfo(hostname = "isolated")
            override fun exec(profile: PcProfile, command: String) = error("Unexpected SSH command")
            override fun send(profile: PcProfile, command: String, input: ByteArray) = error("Unexpected SSH send")
            override fun watchUpdates(profile: PcProfile, manifestUrl: String, onLine: (String) -> Unit) = AutoCloseable {}
            override fun publicKey() = "isolated"
            override fun close() { sshClosed.incrementAndGet() }
        }
        val choices = preferences()
        val gateway = AccountComputerGateway(choices, ssh, account)
        init { gateway.select(OWNER); gateway.connect(PROFILE) }
        fun send(signal: CancelSignal? = null, owner: String = OWNER) =
            gateway.sendToPinnedHost(PROFILE, owner, HEALTH, byteArrayOf(), signal)
        fun async(signal: CancelSignal? = null) = executor.submit<String> { send(signal) }
        override fun close() {
            gateway.close(); executor.shutdownNow()
            assertTrue("account worker remained active", executor.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    /** A real HTTP response with an unfinished body; client disconnect is independently observed as EOF. */
    private class BlockedHttp : AutoCloseable {
        private val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        private val peer = AtomicReference<Socket?>()
        val entered = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        private val worker = Thread({
            try {
                listener.accept().use { socket ->
                    peer.set(socket)
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) { }
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\n".toByteArray())
                    socket.getOutputStream().flush(); entered.countDown()
                    if (socket.getInputStream().read() == -1) disconnected.countDown()
                }
            } catch (_: Exception) { }
        }, "account-relay-http-fixture").apply { isDaemon = true; start() }
        fun request(signal: CancelSignal?): AccountResponse {
            // Execute the production account HTTP transport; only its URL is loopback.
            val method = Class.forName("com.mindtravel.reduction.plugin.standard.settings.account.AccountDeviceClientKt")
                .getDeclaredMethod("accountRequestAt", String::class.java, String::class.java,
                    JSONObject::class.java, String::class.java, CancelSignal::class.java)
            try {
                return method.invoke(null, "http://127.0.0.1:${listener.localPort}/health", "sync/health", null, null, signal) as AccountResponse
            } catch (error: InvocationTargetException) { throw error.targetException }
        }
        override fun close() {
            peer.get()?.close(); listener.close(); worker.join(2_000)
            assertFalse("fixture HTTP peer did not stop", worker.isAlive)
        }
    }

    @Test fun closeRetainsIdentityButRequiresAnExplicitConnectBeforeNewRequests() {
        Fixture().use { f ->
            assertTrue(f.gateway.isConnectedTo(PROFILE))
            f.gateway.close()
            assertEquals(OWNER, f.gateway.pairedHostKey(PROFILE))
            assertFalse("PC11: login credentials survived but transport must be stopped", f.gateway.isConnectedTo(PROFILE))
            assertThrows(IllegalStateException::class.java) { f.send() }
            assertEquals(0, f.requests.get())
            f.gateway.connect(PROFILE)
            assertTrue(f.gateway.isConnectedTo(PROFILE)); assertEquals("fixture", JSONObject(f.send()).getString("library"))
        }
    }

    @Test fun closeCancelsTheActualInFlightHttpRequest() {
        Fixture().use { f -> BlockedHttp().use { http ->
            f.transport = http::request
            val future = f.async()
            assertTrue(http.entered.await(3, TimeUnit.SECONDS))
            val closer = f.executor.submit { f.gateway.close() }
            closer.get(2, TimeUnit.SECONDS)
            assertTrue("PC12: HTTP socket remained open after Stop", http.disconnected.await(2, TimeUnit.SECONDS))
            cancelled(future)
            assertFalse(f.gateway.isConnectedTo(PROFILE))
        } }
    }

    @Test fun callerCancellationOnlyCancelsItsOwnRequest() {
        Fixture().use { f -> BlockedHttp().use { http ->
            f.transport = http::request
            val caller = CancelSignal(); val future = f.async(caller)
            assertTrue(http.entered.await(3, TimeUnit.SECONDS))
            caller.cancel()
            assertTrue(http.disconnected.await(2, TimeUnit.SECONDS)); cancelled(future)
            assertTrue(f.gateway.isConnectedTo(PROFILE))
            f.transport = { reply() }; assertEquals("fixture", JSONObject(f.send()).getString("library"))
        } }
    }

    @Test fun routeAndAccountChangesRejectLateReplies() {
        for (change in listOf("ssh", "account", "stop-reconnect")) Fixture().use { f ->
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            f.transport = { entered.countDown(); assertTrue(release.await(3, TimeUnit.SECONDS)); reply() }
            val future = f.async(); assertTrue(entered.await(2, TimeUnit.SECONDS))
            when (change) {
                "ssh" -> f.gateway.selectSsh()
                "account" -> { f.store.value = session("owner-B"); f.gateway.select("owner-B"); f.gateway.connect(PROFILE) }
                else -> { f.gateway.close(); f.gateway.connect(PROFILE) }
            }
            release.countDown(); cancelled(future)
            assertTrue("retired session was not cancelled for $change", f.signals.first().isCancelled)
            if (change == "ssh") assertFalse(f.gateway.isConnectedTo(PROFILE))
        }
    }

    @Test fun completedRequestsReleaseBothCancellationSubscriptions() {
        Fixture().use { f ->
            val caller = CancelSignal(); f.send(caller)
            val completed = f.signals.single()
            caller.cancel(); f.gateway.close()
            assertFalse("finished request remained linked to caller or session cancellation", completed.isCancelled)
        }
    }

    @Test fun accountIdentityLossClosesTheObservedSessionWithoutImplicitRecovery() {
        Fixture().use { f ->
            f.store.value = session("owner-B")
            assertFalse(f.gateway.isConnectedTo(PROFILE))
            f.store.value = session(OWNER)
            assertEquals(OWNER, f.gateway.pairedHostKey(PROFILE))
            assertFalse("account ABA must not implicitly reopen a retired session", f.gateway.isConnectedTo(PROFILE))
            f.gateway.connect(PROFILE); assertTrue(f.gateway.isConnectedTo(PROFILE))
        }
    }

    @Test fun cancelledConnectCannotReactivateStoppedAccountTransport() {
        Fixture().use { f ->
            f.gateway.close(); val signal = CancelSignal().also { it.cancel() }
            assertThrows(CancellationException::class.java) { f.gateway.connect(PROFILE, signal) }
            assertFalse(f.gateway.isConnectedTo(PROFILE))
        }
    }

    @Test fun cancellationDuringAccountReadRollsBackOnlyTheSessionPublishedByThatConnect() {
        Fixture().use { f ->
            f.gateway.close()
            val signal = CancelSignal()
            var observed = false
            f.store.beforeLoad = {
                f.store.beforeLoad = null
                observed = true
                signal.cancel()
            }
            assertThrows(CancellationException::class.java) { f.gateway.connect(PROFILE, signal) }
            assertTrue("PC12: cancellation must occur after connect's initial check", observed)
            assertFalse("PC12: the cancelled connect left a published account session", f.gateway.isConnectedTo(PROFILE))
            assertEquals(OWNER, f.gateway.pairedHostKey(PROFILE))
            assertThrows(IllegalStateException::class.java) { f.send() }
            assertEquals(0, f.requests.get())
            f.gateway.connect(PROFILE)
            assertTrue("PC16: an explicit later connect can reopen the route", f.gateway.isConnectedTo(PROFILE))
            assertEquals("fixture", JSONObject(f.send()).getString("library"))
        }
    }

    @Test fun cancelledConnectDoesNotRetireANewerSessionPublishedDuringOldRequestCancellation() {
        Fixture().use { f ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val replaced = CountDownLatch(1)
            val callbackFailure = AtomicReference<Throwable?>()
            val caller = CancelSignal()
            f.transport = { signal ->
                val subscription = requireNotNull(signal).onCancel {
                    try {
                        // Retirement runs after the original connect published its candidate.
                        f.gateway.close()
                        f.gateway.connect(PROFILE)
                        caller.cancel()
                    } catch (failure: Throwable) { callbackFailure.set(failure) }
                    finally { replaced.countDown() }
                }
                entered.countDown()
                try { assertTrue(release.await(3, TimeUnit.SECONDS)); reply() }
                finally { subscription.close() }
            }
            val old = f.async()
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                // A persisted account selection is observed by the next connect.
                f.store.value = session("owner-B")
                assertTrue(f.choices.edit().putString(AccountComputerGateway.OWNER, "owner-B").commit())
                assertThrows(CancellationException::class.java) { f.gateway.connect(PROFILE, caller) }
                assertTrue(replaced.await(1, TimeUnit.SECONDS))
                assertNull(callbackFailure.get())
                assertTrue("PC18: an older cancelled connect retired the newer connection", f.gateway.isConnectedTo(PROFILE))
                f.transport = { reply() }
                assertEquals("fixture", JSONObject(f.send(owner = "owner-B")).getString("library"))
            } finally { release.countDown() }
            cancelled(old)
            assertTrue(f.gateway.isConnectedTo(PROFILE))
        }
    }

    companion object {
        private const val OWNER = "owner-A"
        private val PROFILE = AccountComputerGateway.PROFILE
        private const val HEALTH = "curl -s http://127.0.0.1:8780/personal/health"
        private fun session(owner: String) = JSONObject().put("token", "fixture-bearer-value-1234567890123456").put("expiresAt", 1_000_000L).put("owner", owner).toString()
        private fun reply() = AccountResponse(200, "{\"protocol\":\"personal-library-v3\",\"library\":\"fixture\"}")
        private fun cancelled(future: Future<String>) {
            val failure = assertThrows(ExecutionException::class.java) { future.get(2, TimeUnit.SECONDS) }
            assertTrue("expected cancellation, got ${failure.cause}", failure.cause is CancellationException)
        }
        private fun preferences(): SharedPreferences {
            val values = ConcurrentHashMap<String, String>()
            return Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
                when (method.name) {
                    "contains" -> values.containsKey(args[0] as String)
                    "getString" -> values[args[0]] ?: args[1]
                    "edit" -> {
                        val pending = mutableMapOf<String, String?>()
                        Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { editor, op, input ->
                            when (op.name) {
                                "putString" -> editor.also { pending[input[0] as String] = input[1] as String? }
                                "remove" -> editor.also { pending[input[0] as String] = null }
                                "commit" -> { pending.forEach { (key,value) -> if (value == null) values.remove(key) else values[key] = value }; true }
                                else -> error("Unexpected preference operation ${op.name}")
                            }
                        }
                    }
                    else -> error("Unexpected preferences read ${method.name}")
                }
            } as SharedPreferences
        }
    }
}
