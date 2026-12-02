package com.mindtravel.reduction.platform.android.feature.pc.ui

import com.mindtravel.reduction.platform.android.pc.ui.ComputerAccess
import com.mindtravel.reduction.platform.android.pc.ui.PcController
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import kotlinx.coroutines.*
import org.json.JSONObject
import org.json.JSONArray
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger
import java.io.File
import java.security.MessageDigest
import java.time.Instant

class PcControllerReadinessTest {
    private class Fixture(timeout: Long = 5_000, val account: Boolean = false) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val executor = Executors.newFixedThreadPool(4) as ThreadPoolExecutor
        val dispatcher = executor.asCoroutineDispatcher()
        val time = AtomicLong(100)
        val checked = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val calls = AtomicInteger()
        val events = CopyOnWriteArrayList<String>()
        val signals = CopyOnWriteArrayList<CancelSignal>()
        val releaseOnClose = CopyOnWriteArrayList<CountDownLatch>()
        private val records = ArrayList<JSONObject>()
        private var eventCursor = 0
        @Volatile var pinSuffix = ""
        @Volatile var settings = AppSettings(pcHost = "fixture.invalid", pcUser = "reduction-sync")
        @Volatile var transportAlive = true
        @Volatile var verify: (PcProfile, CancelSignal) -> ComputerAccess = { _, _ ->
            throw IllegalStateException("fixture relay unavailable")
        }
        val gateway = object : PcGateway {
            override fun isConnected() = transportAlive
            override fun connect(profile: PcProfile) { transportAlive = true }
            override fun info(profile: PcProfile) = PcInfo(hostname = "fixture")
            override fun exec(profile: PcProfile, command: String) = "command output"
            override fun send(profile: PcProfile, command: String, input: ByteArray) = error("unexpected send")
            override fun watchUpdates(profile: PcProfile, manifestUrl: String, onLine: (String) -> Unit) = AutoCloseable {}
            override fun publicKey() = "fixture-phone"
            override fun pairedHostKey(profile: PcProfile) = "fixture-pin-" + profile.host + pinSuffix
            override fun close() { transportAlive = false }
        }
        fun profile() = PcProfile(settings.pcHost, settings.pcPort, settings.pcUser)
        val controller = PcController(object : SettingsGateway { override fun load() = settings }, gateway,
            object : EventSink {
                override fun emit(event: NativeEvent) {
                    if (event is NativeEvent.PcError) failed.countDown()
                    if (event is NativeEvent.PcConnection) events += event.state
                }
            }, scope, { profile, signal ->
                calls.incrementAndGet()
                signals += signal
                checked.countDown()
                verify(profile, signal)
            }, "", configuredProfile = ::profile, accountSelected = { account }, clock = time::get,
            checkTimeoutMs = timeout, ioDispatcher = dispatcher)
        private val initialObservation = JSONObject(controller.statusJson())
        fun observe(event: String, details: JSONObject = JSONObject()) {
            val status = JSONObject(controller.statusJson())
            val emitted = events.toList()
            records += JSONObject().put("event", event).put("status", status)
                .put("isConnected", controller.isConnected())
                .put("nativeEvents", JSONArray(emitted.drop(eventCursor)))
                .put("probeCalls", calls.get()).put("cancelledSignals", JSONArray(signals.map { it.isCancelled }))
                .put("clock", time.get()).put("details", details)
            eventCursor = emitted.size
        }
        fun saveScenario(id: String) {
            scenarios += JSONObject().put("id", id).put("initial", initialObservation).put("records", JSONArray(records))
        }
        fun awaitState(expected: String) {
            await { controller.state() == expected }
            assertEquals(expected, controller.state())
        }
        fun idle() = await { executor.activeCount == 0 && executor.queue.isEmpty() }
        override fun close() {
            controller.close()
            releaseOnClose.forEach(CountDownLatch::countDown)
            scope.cancel()
            dispatcher.close()
            assertTrue("probe worker did not stop", executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun sshSessionAloneCannotMakeTheComputerAvailable() {
        Fixture().use { f ->
            f.controller.connect()
            assertTrue("PC04: business route was never checked", f.checked.await(3, TimeUnit.SECONDS))
            f.awaitState("unavailable")
            assertFalse("PC04: availability came from SSH", f.controller.isConnected())
        }
    }

    @Test fun manualRelayFailureRevokesAvailabilityEvenIfSshIsAlive() {
        Fixture().use { f ->
            f.controller.info("probe")
            assertTrue("PC04: no failure event", f.failed.await(3, TimeUnit.SECONDS))
            assertEquals("unavailable", f.controller.state())
            assertFalse(f.controller.isConnected())
        }
    }

    @Test fun onlyTheCurrentVerifiedReplyCanEnableReadinessAndItExpires() {
        Fixture().use { f ->
            f.verify = { _, _ -> ComputerAccess.READY }
            f.controller.connect()
            f.awaitState("connected")
            val receipt = JSONObject(f.controller.statusJson())
            assertTrue(receipt.getLong("checkedAt") > 0)
            assertEquals(15_000, receipt.getInt("validForMs"))
            f.time.addAndGet(15_000)
            assertEquals("checking", f.controller.state())
            assertFalse(f.controller.isConnected())
            assertEquals(0, JSONObject(f.controller.statusJson()).getInt("validForMs"))
            f.controller.refresh()
            f.awaitState("connected")
            assertEquals(2, f.calls.get())
        }
    }

    @Test fun accountCredentialsCannotProveThatTheComputerIsReachable() {
        Fixture(account = true).use { f ->
            f.controller.connect()
            f.awaitState("unavailable")
            assertFalse(f.controller.isConnected())
            assertEquals("account", JSONObject(f.controller.statusJson()).getString("transport"))
            assertFalse(JSONObject(f.controller.statusJson()).getBoolean("sshConnected"))
        }
    }

    @Test fun missingPairingAndAuthorizationCannotBecomeReady() {
        for (access in listOf(ComputerAccess.PAIRING_REQUIRED, ComputerAccess.AUTHORIZATION_REQUIRED)) {
            Fixture().use { f ->
                f.verify = { _, _ -> access }
                f.controller.connect()
                f.awaitState(access.wire)
                assertFalse(f.controller.isConnected())
                f.verify = { _, _ -> ComputerAccess.READY }
                f.time.addAndGet(5_000)
                f.controller.refresh()
                f.awaitState("connected")
            }
        }
    }

    @Test fun aLateReplyFromBeforeStopCannotReconnect() {
        Fixture().use { f ->
            val release = CountDownLatch(1)
            f.verify = { _, _ -> release.await(3, TimeUnit.SECONDS); ComputerAccess.READY }
            f.controller.connect()
            assertTrue(f.checked.await(3, TimeUnit.SECONDS))
            f.controller.close()
            assertTrue(f.signals.single().isCancelled)
            release.countDown()
            f.idle()
            f.controller.refresh()
            f.controller.retryPairedConnection(f.profile())
            assertEquals("stopped", f.controller.state())
            assertFalse(f.events.contains("connected"))
        }
    }

    @Test fun switchingAwayAndBackCannotAcceptAnOldReply() {
        Fixture().use { f ->
            val release = CountDownLatch(1)
            f.verify = { _, _ ->
                if (f.calls.get() == 1) { release.await(3, TimeUnit.SECONDS); ComputerAccess.AUTHORIZATION_REQUIRED }
                else ComputerAccess.READY
            }
            f.controller.connect()
            assertTrue(f.checked.await(3, TimeUnit.SECONDS))
            val oldGeneration = f.controller.generation(f.profile())
            f.settings = f.settings.copy(pcHost = "second.invalid")
            f.controller.profileChanged()
            f.awaitState("connected")
            f.settings = f.settings.copy(pcHost = "fixture.invalid")
            f.controller.profileChanged()
            f.awaitState("connected")
            release.countDown()
            f.idle()
            f.controller.requestFailed(f.profile(), oldGeneration, IllegalStateException("late failure"))
            assertEquals("connected", f.controller.state())
            assertFalse(f.events.contains("authorization-required"))
        }
    }

    @Test fun timeoutCancelsTheActualProbeAndRejectsItsLateSuccess() {
        Fixture(timeout = 50).use { f ->
            f.verify = { _, signal ->
                val cancelled = CountDownLatch(1)
                signal.onCancel { cancelled.countDown() }.use {
                    assertTrue(cancelled.await(3, TimeUnit.SECONDS))
                }
                ComputerAccess.READY
            }
            f.controller.info("timed")
            assertTrue(f.failed.await(3, TimeUnit.SECONDS))
            f.idle()
            assertEquals("unavailable", f.controller.state())
            assertFalse(f.events.contains("connected"))
        }
    }

    @Test fun currentRequestFailureRevokesAHealthyReceiptAndRecoveryRequiresAnotherCheck() {
        Fixture().use { f ->
            f.verify = { _, _ -> ComputerAccess.READY }
            f.controller.connect()
            f.awaitState("connected")
            f.controller.requestFailed(f.profile(), f.controller.generation(f.profile()), IllegalStateException("relay closed"))
            assertEquals("unavailable", f.controller.state())
            f.time.addAndGet(5_000)
            f.controller.refresh()
            f.awaitState("connected")
            assertEquals(2, f.calls.get())
        }
    }

    @Test fun shellCommandSuccessCannotGrantReadiness() {
        Fixture().use { f ->
            f.settings = f.settings.copy(pcUser = "ordinary")
            f.controller.exec("command", "echo fixture")
            f.idle()
            assertFalse(f.controller.isConnected())
            assertFalse(f.events.contains("connected"))
        }
    }


    private class Probe(
        private val access: ComputerAccess = ComputerAccess.READY,
        private val failure: Exception? = null
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        fun install(fixture: Fixture) {
            fixture.releaseOnClose += release
            fixture.verify = { _, _ ->
                entered.countDown()
                try {
                    check(release.await(5, TimeUnit.SECONDS)) { "controlled probe was not released" }
                    failure?.let { throw it }
                    access
                } finally { returned.countDown() }
            }
        }
        fun awaitEntered() = assertTrue("probe did not start", entered.await(3, TimeUnit.SECONDS))
        fun finish(fixture: Fixture, expected: String) {
            release.countDown()
            assertTrue(returned.await(3, TimeUnit.SECONDS))
            fixture.awaitState(expected)
        }
    }

    @Test fun documentedSuccessExpiryFailureAndRestartUseObservedStates() {
        Fixture().use { f ->
            val first = Probe().also { it.install(f) }
            f.controller.connect(); first.awaitEntered(); f.observe("PC01")
            first.finish(f, "connected"); f.observe("PC02")

            val expired = Probe().also { it.install(f) }
            f.time.addAndGet(15_000); f.controller.refresh()
            expired.awaitEntered(); f.observe("PC05")
            expired.finish(f, "connected"); f.observe("PC02")

            f.controller.requestFailed(f.profile(), f.controller.generation(f.profile()), IllegalStateException("current route failed"))
            f.observe("PC06")
            val recovery = Probe().also { it.install(f) }
            f.time.addAndGet(5_000); f.controller.refresh()
            recovery.awaitEntered(); f.observe("PC09")
            val recoveryGeneration = f.controller.generation(f.profile())
            f.controller.close(); f.observe("PC12")
            recovery.release.countDown(); f.idle()
            f.observe("PC19", JSONObject().put("oldProbeFinished", recovery.returned.count == 0L)
                .put("oldGeneration", recoveryGeneration))

            val restarted = Probe().also { it.install(f) }
            f.controller.connect(); restarted.awaitEntered(); f.observe("PC16")
            restarted.finish(f, "connected"); f.observe("PC02")
            f.controller.close(); f.observe("PC11")
            f.saveScenario("success-expiry-failure-restart")
        }
    }

    @Test fun documentedMissingRequirementsAndRecoveryUseObservedStates() {
        for (access in listOf(ComputerAccess.PAIRING_REQUIRED, ComputerAccess.AUTHORIZATION_REQUIRED)) {
            Fixture().use { f ->
                val missing = Probe(access).also { it.install(f) }
                f.controller.connect(); missing.awaitEntered(); f.observe("PC01")
                missing.finish(f, access.wire); f.observe("PC03")
                f.controller.close(); f.observe("PC13")
                f.saveScenario("stop-" + access.wire)
            }
        }
        Fixture().use { f ->
            val missing = Probe(ComputerAccess.AUTHORIZATION_REQUIRED).also { it.install(f) }
            f.controller.connect(); missing.awaitEntered(); f.observe("PC01")
            missing.finish(f, ComputerAccess.AUTHORIZATION_REQUIRED.wire); f.observe("PC03")
            val permitted = Probe().also { it.install(f) }
            f.time.addAndGet(5_000); f.controller.refresh()
            permitted.awaitEntered(); f.observe("PC08")
            permitted.finish(f, "connected"); f.observe("PC02")
            f.controller.close(); f.observe("PC11")
            f.saveScenario("authorization-recovery")
        }
    }

    @Test fun documentedFailureAndDisconnectedStopUseObservedStates() {
        Fixture().use { f ->
            val failed = Probe(failure = IllegalStateException("fixture relay refused")).also { it.install(f) }
            f.controller.connect(); failed.awaitEntered(); f.observe("PC01")
            failed.finish(f, "unavailable"); f.observe("PC04")
            f.controller.close(); f.observe("PC14")
            f.saveScenario("failed-handshake-stop")
        }
        Fixture().use { f ->
            f.controller.close(); f.observe("PC15")
            f.saveScenario("stop-before-connect")
        }
    }

    @Test fun documentedConfigurationChangesRejectLateRepliesInCheckingAndReady() {
        for (readyBeforeOldReply in listOf(false, true)) {
            Fixture().use { f ->
                val old = Probe(ComputerAccess.AUTHORIZATION_REQUIRED).also { it.install(f) }
                f.controller.connect(); old.awaitEntered(); f.observe("PC01")
                val oldProfile = f.profile()
                val oldGeneration = f.controller.generation(oldProfile)

                val current = Probe().also { it.install(f) }
                f.settings = f.settings.copy(pcHost = "second.invalid")
                f.controller.profileChanged(); current.awaitEntered()
                f.observe("PC17", JSONObject().put("oldGeneration", oldGeneration))
                if (readyBeforeOldReply) {
                    current.finish(f, "connected"); f.observe("PC02")
                }
                old.release.countDown()
                assertTrue(old.returned.await(3, TimeUnit.SECONDS))
                if (readyBeforeOldReply) f.idle() else await { f.executor.activeCount == 1 }
                f.observe(if (readyBeforeOldReply) "PC18" else "PC10",
                    JSONObject().put("oldGeneration", oldGeneration).put("oldProbeFinished", old.returned.count == 0L))
                assertFalse(f.events.contains("authorization-required"))
                if (!readyBeforeOldReply) {
                    current.finish(f, "connected"); f.observe("PC02")
                }

                f.controller.requestFailed(oldProfile, oldGeneration, IllegalStateException("old route failure"))
                f.observe("PC18", JSONObject().put("oldGeneration", oldGeneration).put("oldProbeFinished", true))
                val changedIdentity = Probe().also { it.install(f) }
                f.pinSuffix = "-rotated"
                f.controller.refresh(); changedIdentity.awaitEntered(); f.observe("PC07")
                changedIdentity.finish(f, "connected"); f.observe("PC02")
                f.controller.close(); f.observe("PC11")
                f.saveScenario(if (readyBeforeOldReply) "late-reply-while-ready" else "late-reply-while-checking")
            }
        }
    }

    @Test fun documentedAccountHandshakeHasTheSameReadinessContract() {
        Fixture(account = true).use { f ->
            val probe = Probe().also { it.install(f) }
            f.controller.connect(); probe.awaitEntered(); f.observe("PC01")
            probe.finish(f, "connected"); f.observe("PC02")
            val status = JSONObject(f.controller.statusJson())
            assertEquals("account", status.getString("transport"))
            assertFalse(status.getBoolean("sshConnected"))
            f.controller.close(); f.observe("PC11")
            f.saveScenario("account-verified")
        }
    }


    @Test fun aCompletedPairingActionCannotOverrideALaterStop() {
        Fixture().use { f ->
            f.verify = { _, _ -> ComputerAccess.READY }
            f.controller.connect()
            f.awaitState("connected")
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pending = CompletableFuture.runAsync {
                f.controller.changeConnection { _, _ ->
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            f.controller.close()
            release.countDown()
            pending.get(3, TimeUnit.SECONDS)
            f.idle()
            assertEquals("PC19: stale pairing completion restarted a stopped connection", "stopped", f.controller.state())
        }
    }

    @Test fun aFailedConnectionChangeLeavesThePriorTargetSelected() {
        Fixture().use { f ->
            f.verify = { _, _ -> ComputerAccess.READY }
            f.controller.connect()
            f.awaitState("connected")
            val original = f.profile()
            assertThrows(IllegalArgumentException::class.java) {
                f.controller.changeConnection { _, _ -> throw IllegalArgumentException("fixture rejected code") }
            }
            assertEquals(original, f.profile())
            f.awaitState("connected")
        }
    }

    @Test fun stopBeforeTheWorkerStartsPreventsTheQueuedConnectionAction() {
        Fixture().use { f ->
            val change = f.controller.beginConnectionChange()
            f.controller.close()
            var actions = 0
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                f.controller.changeConnection(change) { _, _ -> actions++ }
            }
            assertEquals(0, actions)
            assertEquals("stopped", f.controller.state())
        }
    }

    @Test fun anExplicitManualCheckCanReconnectAfterStop() {
        Fixture().use { f ->
            f.verify = { _, _ -> ComputerAccess.READY }
            f.controller.close()
            f.controller.info("manual-reconnect")
            f.awaitState("connected")
            assertEquals(1, f.calls.get())
        }
    }

    @Test fun aNewExplicitConnectionChangeCanReconnectAfterStop() {
        Fixture().use { f ->
            f.verify = { _, _ -> ComputerAccess.READY }
            f.controller.close()
            f.controller.changeConnection { _, current ->
                assertTrue(current())
                f.settings = f.settings.copy(pcHost = "new-target.invalid")
            }
            f.awaitState("connected")
            assertEquals("new-target.invalid", f.profile().host)
        }
    }

    companion object {
        private val scenarios = CopyOnWriteArrayList<JSONObject>()
        private val controllerSource = "platform/android/src/pc/ui/PcController.kt"
        @JvmStatic @AfterClass fun writeObservedStates() {
            val configured = System.getProperty("reduction.pcConnectionSourceRoot")
            val root = configured?.let(::File) ?: generateSequence(File(".").absoluteFile) { it.parentFile }
                .first { File(it, controllerSource).isFile }
            val paths = listOf(controllerSource,
                "runtime/api/src/pc/PcGateway.kt",
                "runtime/api/src/pc/PcCommandResult.kt",
                "platform/android/test/feature/pc/ui/PcControllerReadinessTest.kt",
                "docs/platform/android/computer-connection.md")
            val hashes = JSONObject()
            for (path in paths) hashes.put(path, MessageDigest.getInstance("SHA-256").digest(File(root, path).readBytes())
                .joinToString("") { "%02x".format(it) })
            val destination = requireNotNull(System.getProperty("reduction.pcConnectionEvidence",
                "build/reports/computer-connection/observed.json"))
            File(destination).apply {
                parentFile?.mkdirs()
                writeText(JSONObject().put("schema", 1).put("producer", "PcControllerReadinessTest")
                    .put("observedAtUtc", Instant.now().toString()).put("sourceRoot", root.absolutePath)
                    .put("sourceHash", hashes.getString(controllerSource)).put("sourceHashes", hashes)
                    .put("scenarios", JSONArray(scenarios)).toString(2))
            }
        }
        private fun await(predicate: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!predicate() && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue("Timed out waiting for observed state", predicate())
        }
    }
}
