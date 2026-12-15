package com.mindtravel.reduction.platform.android.pc.ui

import com.mindtravel.reduction.platform.android.pc.ui.ComputerAccess
import com.mindtravel.reduction.platform.android.pc.ui.PcController
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.events.TestEventSink
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.plugin.standard.settings.SettingsCipher
import com.mindtravel.reduction.runtime.config.TestSettingsGateway
import com.mindtravel.reduction.platform.android.update.ui.UpdateControllerTest
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.TestPcGateway
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.platform.android.ui.bridge.AndroidBridge
import com.mindtravel.reduction.platform.android.ui.bridge.PcBridge
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator

class PcNativeAuditTest {
    @get:Rule val temporary = TemporaryFolder()

    private class PcFixture(readSettings: () -> AppSettings) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val time = AtomicLong(100)
        val loads = AtomicInteger()
        val probes = AtomicInteger()
        val transportChecks = AtomicInteger()
        @Volatile var transportAlive = true
        val events = CopyOnWriteArrayList<NativeEvent>()
        var access = ComputerAccess.READY
        private val settingsGateway = object : TestSettingsGateway() {
            override fun load(): AppSettings { loads.incrementAndGet(); return readSettings() }
        }
        val controller = PcController(
            settingsGateway,
            object : TestPcGateway() {
                override fun isConnected() = transportAlive
                override fun isConnectedTo(profile: PcProfile): Boolean {
                    transportChecks.incrementAndGet()
                    return transportAlive
                }
                override fun pairedHostKey(profile: PcProfile) = "fixture-pinned-" + profile.host
                override fun publicKey() = "fixture-public-key"
                override fun info(profile: PcProfile) = PcInfo(hostname = "fixture")
                override fun exec(profile: PcProfile, command: String) = error("Unexpected SSH execution")
                override fun send(profile: PcProfile, command: String, input: ByteArray) = error("Unexpected SSH request")
            },
            TestEventSink(events),
            scope,
            { _, cancellation -> cancellation.ensureActive(); probes.incrementAndGet(); access },
            currentConfig = {
                val settings = settingsGateway.load()
                val profile = PcProfile(settings.pcHost, settings.pcPort, settings.pcUser)
                PcConnectionConfig(profile, profile == PcProfile("", 443, "reduction-sync"))
            },
            clock = time::get,
            ioDispatcher = Dispatchers.Unconfined,
            monitorDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {}
            },
        )
        override fun close() { controller.close(); scope.cancel() }
    }

    @Test fun connectionVerificationChecksOnceAndRenewalsStayWithinTheUpdateInterval() {
        val updateTests = UpdateControllerTest()
        updateTests.temporary.create()
        try {
            updateTests.Fixture(advertised = 1).use { updates ->
                val updater = updates.controller()
                val settings = AppSettings(pcHost = "fixture.invalid", pcUser = "reduction-sync")
                PcFixture { settings }.use { pc ->
                    val signals = AtomicInteger()
                    pc.controller.onVerified = { signals.incrementAndGet(); updater.onComputerVerified() }
                    val observations = JSONArray()
                    repeat(3) { round ->
                        if (round == 0) pc.controller.connect() else {
                            pc.time.addAndGet(15_001)
                            pc.controller.refresh()
                        }
                        val status = JSONObject(pc.controller.statusJson())
                        assertEquals("connected", status.getString("state"))
                        assertTrue(status.getLong("validForMs") > 0)
                        observations.put(JSONObject().put("round", round).put("status", status)
                            .put("probes", pc.probes.get()).put("updateCallbacks", signals.get())
                            .put("manifestRequests", updates.requests.count { it.endsWith("manifest.json") }))
                    }
                    record("connection-verification-update-count", JSONObject().put("observations", observations)
                        .put("installed", updates.host.installAttempts)
                        .put("requests", JSONArray(updates.requests)))
                    assertEquals(3, pc.probes.get())
                    assertEquals(3, signals.get())
                    assertEquals("Only the first verified connection was due for an update check",
                        1, updates.requests.count { it.endsWith("manifest.json") })
                    assertEquals(0, updates.host.installAttempts)
                }
            }
        } finally { updateTests.temporary.delete() }
    }

    @Test fun nativeInfoOnlyReportsSuccessAfterVerifiedAccess() {
        val settings = AppSettings(pcHost = "fixture.invalid", pcUser = "reduction-sync")
        val observations = JSONArray()
        for (access in ComputerAccess.entries) PcFixture { settings }.use { pc ->
            pc.access = access
            pc.controller.info("audit-info")
            val infos = pc.events.filter { it.wire == "onPcInfo" }
            val errors = pc.events.filter { it.wire == "onPcError" }
            val status = JSONObject(pc.controller.statusJson())
            if (access == ComputerAccess.READY) {
                val value = JSONObject(infos.single().arguments[1].toString())
                assertTrue(value.getJSONObject("relay").getLong("checkedAt") > 0)
                assertTrue(errors.isEmpty())
            } else {
                assertTrue(infos.isEmpty())
                assertEquals(1, errors.size)
                assertEquals(0L, status.getLong("validForMs"))
            }
            observations.put(JSONObject().put("access", access.name).put("status", status)
                .put("nativeInfo", JSONArray(infos.map { JSONObject(it.arguments[1].toString()) }))
                .put("errors", errors.size))
        }
        val pcMethods = AndroidBridge::class.java.declaredMethods
            .filter { it.isAnnotationPresent(android.webkit.JavascriptInterface::class.java) && it.name.startsWith("pc") }
            .map { it.name }.sorted()
        record("native-info-and-bridge-surface", JSONObject().put("observations", observations)
            .put("exportedPcBridgeMethods", JSONArray(pcMethods)))
    }

    private class CountingLedger(private val inner: com.mindtravel.reduction.runtime.api.storage.LedgerConnection) :
        com.mindtravel.reduction.runtime.api.storage.LedgerConnection {
        val transactions = AtomicInteger()
        override fun <T> transaction(work: (com.mindtravel.reduction.runtime.api.storage.LedgerSql) -> T): T =
            inner.transaction { transactions.incrementAndGet(); work(it) }
        override fun <T> writeTransaction(work: (com.mindtravel.reduction.runtime.api.storage.LedgerSql) -> T): T =
            inner.writeTransaction { transactions.incrementAndGet(); work(it) }
    }

    @Test fun stableForegroundStatusReadsReuseOneSettingsSnapshotPerObservation() {
        val settings = AppSettings(pcHost = "fixture.invalid", pcUser = "reduction-sync")
        PcFixture { settings }.use { pc ->
            pc.controller.connect()
            assertEquals("connected", pc.controller.state())
            val report = JSONObject()
            val failures = mutableListOf<String>()
            for ((label, reads) in listOf("60s" to 60, "10min" to 600)) {
                pc.loads.set(0)
                pc.transportChecks.set(0)
                val started = System.nanoTime()
                repeat(reads) {
                    val status = JSONObject(pc.controller.statusJson())
                    assertEquals("connected", status.getString("state"))
                    assertTrue(status.getLong("validForMs") > 0)
                }
                val elapsed = System.nanoTime() - started
                val loads = pc.loads.get()
                val checks = pc.transportChecks.get()
                report.put(label, JSONObject().put("statusReads", reads).put("settingsLoads", loads)
                    .put("transportChecks", checks).put("elapsedNs", elapsed))
                if (loads != reads) failures += "$label status reads loaded settings $loads times instead of $reads"
                if (checks != reads) failures += "$label status reads checked transport $checks times instead of $reads"
            }
            pc.loads.set(0)
            pc.transportChecks.set(0)
            pc.probes.set(0)
            repeat(120) {
                pc.time.addAndGet(500)
                pc.controller.refresh()
            }
            val monitorProbes = pc.probes.get()
            val monitorLoads = pc.loads.get()
            val monitorChecks = pc.transportChecks.get()
            if (monitorProbes != 4) failures += "validity expiry renewed $monitorProbes times instead of 4"
            if (monitorLoads != 0) failures += "500ms host refresh loaded settings $monitorLoads times in steady state"
            report.put("monitor", JSONObject().put("ticks", 120).put("settingsLoads", monitorLoads)
                .put("probes", monitorProbes).put("transportChecks", monitorChecks))
            pc.transportAlive = false
            pc.access = ComputerAccess.AUTHORIZATION_REQUIRED
            val beforeDisconnect = pc.probes.get()
            pc.time.addAndGet(500)
            pc.controller.refresh()
            val disconnectProbes = pc.probes.get()
            val disconnectState = pc.controller.state()
            if (disconnectProbes != beforeDisconnect + 1) failures += "disconnect did not start exactly one fresh check"
            if (disconnectState != "authorization-required") failures += "disconnect state was $disconnectState"
            report.put("disconnect", JSONObject().put("state", disconnectState)
                .put("probes", disconnectProbes).put("transportChecks", pc.transportChecks.get()))
            record("stable-foreground-reads", report)
            File("build/reports/phone-performance").mkdirs()
            File("build/reports/phone-performance/stable-foreground-reads.json").writeText(report.toString(2))
            assertTrue(failures.joinToString("; "), failures.isEmpty())
        }
    }

    @Test fun bridgeReadCountsAndDatabaseWaitAreMeasuredAtTheRealStoreBoundary() {
        val ledger = CountingLedger(JdbcLedger(File(temporary.root, "settings.sqlite3")))
        val store = PersonalStore(ledger)
        val settings = LibrarySettings(store, diagnosticLog = { null })
        val cipher = SettingsCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())
        settings.importLegacy(cipher, AppSettings(pcHost = "fixture.invalid", pcUser = "reduction-sync"))
        val loadEntered = AtomicReference<CountDownLatch?>()
        PcFixture { loadEntered.get()?.countDown(); settings.load(cipher) }.use { pc ->
            val bridge = PcBridge(pc.controller)
            pc.loads.set(0)
            ledger.transactions.set(0)
            val began = System.nanoTime()
            assertEquals("disconnected", JSONObject(bridge.status()).getString("state"))
            val statusNanos = System.nanoTime() - began
            val statusLoads = pc.loads.get()
            val statusTransactions = ledger.transactions.get()
            pc.loads.set(0)
            ledger.transactions.set(0)
            assertEquals("disconnected", bridge.state())
            val stateLoads = pc.loads.get()
            val stateTransactions = ledger.transactions.get()
            assertEquals("statusJson must read current settings once per observation", 1, statusLoads)
            assertEquals("statusJson must run one settings transaction per observation", 1, statusTransactions)
            assertEquals("state must read current settings once per observation", 1, stateLoads)
            assertEquals("state must run one settings transaction per observation", 1, stateTransactions)

            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val readerThread = AtomicReference<Thread>()
            val workers = Executors.newFixedThreadPool(2)
            try {
                // A read-only load would use a WAL snapshot without waiting. Clear the one-time
                // role-name marker so this load performs its real metadata write at SQLite.
                store.transaction { setMeta("schema.role-names", null) }
                val writer = workers.submit {
                    store.transaction {
                        setMeta("fixture-held-transaction", "committed")
                        held.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                }
                assertTrue(held.await(2, TimeUnit.SECONDS))
                loadEntered.set(entered)
                val start = System.nanoTime()
                val read = workers.submit<String> {
                    readerThread.set(Thread.currentThread())
                    bridge.status()
                }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                var stack = readerThread.get().stackTrace.map { it.className + "." + it.methodName }
                while (stack.none { it.startsWith("org.sqlite.core.NativeDB.") }) {
                    check(System.nanoTime() < deadline) { "SQLite wait stack not observed: $stack" }
                    Thread.yield()
                    stack = readerThread.get().stackTrace.map { it.className + "." + it.methodName }
                }
                assertFalse("Read completed while the actual store transaction was still held", read.isDone)
                assertTrue(stack.any { it.contains("JdbcLedger") })
                val observedWait = System.nanoTime() - start
                release.countDown()
                writer.get(2, TimeUnit.SECONDS)
                assertEquals("disconnected", JSONObject(read.get(2, TimeUnit.SECONDS)).getString("state"))
                record("bridge-store-read", JSONObject().put("statusSettingsLoads", statusLoads)
                    .put("statusSettingsTransactions", statusTransactions)
                    .put("rawStateSettingsLoads", stateLoads).put("rawStateSettingsTransactions", stateTransactions)
                    .put("statusElapsedNs", statusNanos)
                    .put("controlledWaitObservedNs", observedWait).put("blockedStack", JSONArray(stack))
                    .put("controlledContention", true).put("devicePerformanceClaim", false))
            } finally {
                release.countDown()
                loadEntered.set(null)
                workers.shutdownNow()
                assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS))
            }
        }
    }

    private fun record(name: String, value: JSONObject) {
        System.getenv("REDUCTION_NATIVE_AUDIT_DIR")?.let {
            File(it).apply { mkdirs() }.resolve("$name.json").writeText(value.toString(2))
        }
    }
}
