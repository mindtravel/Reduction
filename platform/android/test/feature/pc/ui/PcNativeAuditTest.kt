package com.mindtravel.reduction.platform.android.feature.pc.ui

import com.mindtravel.reduction.platform.android.pc.ui.ComputerAccess
import com.mindtravel.reduction.platform.android.pc.ui.PcController
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.plugin.standard.settings.SettingsCipher
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.platform.android.feature.update.ui.UpdateControllerTest
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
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
        val events = CopyOnWriteArrayList<NativeEvent>()
        val watchStarted = CountDownLatch(1)
        val line = AtomicReference<((String) -> Unit)?>()
        var access = ComputerAccess.READY
        val controller = PcController(
            object : SettingsGateway {
                override fun load(): AppSettings { loads.incrementAndGet(); return readSettings() }
            },
            object : PcGateway {
                override fun isConnected() = true
                override fun connect(profile: PcProfile) = Unit
                override fun pairedHostKey(profile: PcProfile) = "fixture-pinned-" + profile.host
                override fun publicKey() = "fixture-public-key"
                override fun info(profile: PcProfile) = PcInfo(hostname = "fixture")
                override fun exec(profile: PcProfile, command: String) = error("Unexpected SSH execution")
                override fun send(profile: PcProfile, command: String, input: ByteArray) = error("Unexpected SSH request")
                override fun watchUpdates(profile: PcProfile, manifestUrl: String, onLine: (String) -> Unit): AutoCloseable {
                    line.set(onLine)
                    watchStarted.countDown()
                    return AutoCloseable { line.set(null) }
                }
                override fun close() = Unit
            },
            object : EventSink { override fun emit(event: NativeEvent) { events += event } },
            scope,
            { _, cancellation -> cancellation.ensureActive(); probes.incrementAndGet(); access },
            "https://updates.fixture.invalid/Reduction/manifest.json",
            clock = time::get,
            ioDispatcher = Dispatchers.Unconfined,
        )
        override fun close() { controller.close(); scope.cancel() }
    }

    @Test fun readinessRenewalsDoNotPretendToBeDesktopUpdateNotifications() {
        val updateTests = UpdateControllerTest()
        updateTests.temporary.create()
        try {
            updateTests.Fixture(advertised = 1).use { updates ->
                val updater = updates.controller()
                val settings = AppSettings(pcHost = "fixture.invalid", pcUser = "reduction-sync")
                PcFixture { settings }.use { pc ->
                    val signals = AtomicInteger()
                    pc.controller.onUpdateSignal = { signals.incrementAndGet(); updater.check() }
                    updater.onForeground()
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
                    record("renewal-update-count", JSONObject().put("observations", observations)
                        .put("watchWasStarted", pc.watchStarted.count == 0L)
                        .put("installed", updates.host.installAttempts)
                        .put("requests", JSONArray(updates.requests)))
                    assertEquals(3, pc.probes.get())
                    assertEquals("docs/platform/android/update.md PC02: connection verification must not signal a new version", 0, signals.get())
                    assertEquals("Only the foreground update check was due", 1, updates.requests.size)
                    assertEquals(0, updates.host.installAttempts)
                }
            }
        } finally { updateTests.temporary.delete() }
    }

    @Test fun anActualDesktopUpdateLineStillTriggersOneManifestCheck() {
        val updateTests = UpdateControllerTest()
        updateTests.temporary.create()
        try {
            updateTests.Fixture(advertised = 1).use { updates ->
                val updater = updates.controller()
                val settings = AppSettings(pcHost = "fixture.invalid", pcUser = "ordinary")
                PcFixture { settings }.use { pc ->
                    val signals = AtomicInteger()
                    pc.controller.onUpdateSignal = { signals.incrementAndGet(); updater.check() }
                    updater.onForeground()
                    pc.controller.connect()
                    assertTrue(pc.watchStarted.await(2, TimeUnit.SECONDS))
                    val before = updates.requests.count { it.endsWith("manifest.json") }
                    val beforeSignals = signals.get()
                    val listener = requireNotNull(pc.line.get())
                    listener("diagnostic output")
                    listener("UPDATE ")
                    assertEquals(beforeSignals, signals.get())
                    updates.manifest.put("versionCode", 2)
                    listener("UPDATE 2")
                    assertEquals(beforeSignals + 1, signals.get())
                    assertEquals(before + 1, updates.requests.count { it.endsWith("manifest.json") })
                    assertEquals("ready", updater.state())
                    assertEquals(0, updates.host.installAttempts)
                    record("actual-update-line", JSONObject().put("manifestRequestsBefore", before)
                        .put("manifestRequestsAfter", updates.requests.count { it.endsWith("manifest.json") })
                        .put("callbackDelta", signals.get() - beforeSignals).put("updateState", updater.state())
                        .put("installed", updates.host.installAttempts))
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

    @Test fun bridgeReadCountsAndDatabaseWaitAreMeasuredAtTheRealStoreBoundary() {
        val ledger = JdbcLedger(File(temporary.root, "settings.sqlite3"))
        val store = PersonalStore(ledger)
        val settings = LibrarySettings(store, diagnosticLog = { null })
        val cipher = SettingsCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())
        settings.importLegacy(cipher, AppSettings(pcHost = "fixture.invalid", pcUser = "reduction-sync"))
        val loadEntered = AtomicReference<CountDownLatch?>()
        PcFixture { loadEntered.get()?.countDown(); settings.load(cipher) }.use { pc ->
            val bridge = PcBridge(pc.controller)
            pc.loads.set(0)
            val began = System.nanoTime()
            assertEquals("disconnected", JSONObject(bridge.status()).getString("state"))
            val statusNanos = System.nanoTime() - began
            val statusLoads = pc.loads.get()
            pc.loads.set(0)
            assertEquals("disconnected", bridge.state())
            val stateLoads = pc.loads.get()

            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val readerThread = AtomicReference<Thread>()
            val workers = Executors.newFixedThreadPool(2)
            try {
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
                    .put("rawStateSettingsLoads", stateLoads).put("statusElapsedNs", statusNanos)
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
