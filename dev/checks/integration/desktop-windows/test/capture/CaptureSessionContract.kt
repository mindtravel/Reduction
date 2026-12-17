package com.mindtravel.reduction.checks.desktopwindows.capture

import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureCoordinator
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureOwner
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureRecording
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureSource
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureSubmission
import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime
import com.mindtravel.reduction.plugin.device.desktopcapture.ProcessCaptureRecording
import com.mindtravel.reduction.platform.windows.WindowsPcm

import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private class CaptureWork : Executor {
    val pending = java.util.ArrayDeque<Runnable>()
    override fun execute(command: Runnable) { pending.add(command) }
    fun drain() { while(pending.isNotEmpty()) pending.removeFirst().run() }
}
private class CaptureClientFixture(val coordinator: CaptureCoordinator, kind: CaptureOwner = CaptureOwner.Pet) {
    val owner = coordinator.register(JSONObject().put("protocol",2).put("ownerId",UUID.randomUUID().toString()).put("kind",kind.name))
    private var sequence = 0
    fun request(action: String, id: String? = null) = JSONObject().put("ownerId",owner.getString("ownerId"))
        .put("epoch",owner.getString("epoch")).put("token",owner.getString("token")).put("action",action)
        .put("commandId",UUID.randomUUID().toString()).put("sequence",++sequence).apply { if(id != null) put("captureId",id) }
    fun begin(id: String = UUID.randomUUID().toString(), source: CaptureSource = CaptureSource.HostMicrophone): String {
        coordinator.command(request("Begin",id).put("source",source.name).put("purpose","Chat")); return id
    }
    fun send(action: String, id: String? = null) = coordinator.command(request(action,id))
    fun state(id: String) = coordinator.renew(owner.getString("ownerId"),JSONObject().put("epoch",owner.getString("epoch")).put("token",owner.getString("token")))
        .getJSONArray("captures").objects().single { it.getString("id") == id }
    fun upload(ticket: String, audio: ByteArray) = coordinator.upload(ticket,owner.getString("ownerId"),owner.getString("epoch"),owner.getString("token"),audio)
}
private fun fixtureWav(): ByteArray = ByteArray(6444).apply {
    "RIFF".toByteArray().copyInto(this); "WAVEfmt ".toByteArray().copyInto(this,8); "data".toByteArray().copyInto(this,36)
    java.nio.ByteBuffer.wrap(this).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
        putInt(4,6436); putInt(16,16); putShort(20,1); putShort(22,1); putInt(24,16000); putInt(28,32000)
        putShort(32,2); putShort(34,16); putInt(40,6400)
    }
}

internal fun verifyCaptureSessions() {
    verifyCaptureDiagnosticRelease()
    verifyCaptureOutputYield()
    verifyCaptureYieldDeadline()
    verifyCaptureDiscardDuringYield()
    verifyPendingTaskResultWaitsForRecordingStart()
    verifyHangingSpeechStopIsForceEnded()
    verifyCaptureYieldStateMachine()
    verifyCaptureHoldersStartYieldForced()
    verifyCaptureHoldersReleaseFailure()
    verifySpeechStopReleasesControllerLock()
    var now = 100L
    var opened = 0
    var released = 0
    val sent = mutableListOf<CaptureSubmission>()
    val work = CaptureWork()
    // Contract test that drives the production class directly because the class has no plugin-facing factory; changing the constructor must change this test.
    val coordinator = CaptureCoordinator({
        opened++
        object : CaptureRecording {
            override fun awaitReady() = true
            override fun release(): ByteArray { released++; return fixtureWav() }
        }
    },{ sent.add(it) },{now},work)
    try {
        val pet = CaptureClientFixture(coordinator)
        val page = CaptureClientFixture(coordinator,CaptureOwner.Page)
        val early = pet.begin()
        check(runCatching { page.begin() }.isFailure)
        pet.send("Discard",early)
        check(released == 0)
        work.drain()
        check(opened == 1 && released == 1 && sent.isEmpty())
        check(pet.state(early).getString("state") == "Released")
        check(runCatching { pet.begin(early) }.isFailure)
        val current = page.begin()
        work.drain()
        check(page.state(current).getString("state") == "Recording")
        pet.send("Discard",current)
        check(page.state(current).getString("state") == "Recording")
        check(runCatching { page.send("CommitSend",current) }.isFailure)
        page.send("PrepareSend",current); work.drain()
        val command = page.request("CommitSend",current)
        val first = coordinator.command(command).getJSONObject("capture").getString("submissionId")
        check(coordinator.command(command).getJSONObject("capture").getString("submissionId") == first)
        work.drain()
        check(sent.size == 1 && sent.single().captureId == current)
        check(runCatching { page.send("Discard",current) }.exceptionOrNull()?.message == "AlreadySubmitted")
        val close = page.request("CloseOwner")
        check(coordinator.command(close).getBoolean("released"))
        val read = page.request("GetReceipt").put("receiptFor",close.getString("commandId"))
        check(coordinator.command(read).getBoolean("released"))
        check(runCatching { page.state(current) }.isFailure)
        val disconnected = pet.begin()
        now += CaptureCoordinator.LEASE_MS+1; coordinator.expire(); work.drain()
        // The reservation lapsed before the worker opened anything, so the device is freed without a microphone.
        check(released == 2 && opened == 2 && sent.size == 1)
        check(runCatching { pet.send("CommitSend",disconnected) }.isFailure)
        val browser = CaptureClientFixture(coordinator,CaptureOwner.Page)
        val browserId = browser.begin(source=CaptureSource.BrowserStream)
        check(runCatching { browser.send("PrepareSend",browserId) }.isFailure)
        val prepared = coordinator.command(browser.request("PrepareSend",browserId).put("resourceStopped",true)).getJSONObject("capture")
        val ticket = prepared.getString("ticket")
        now += CaptureCoordinator.LEASE_MS+1; coordinator.expire()
        check(runCatching { browser.upload(ticket,fixtureWav()) }.isFailure)
        check(runCatching { browser.send("CommitSend",browserId) }.isFailure)
        check(sent.size == 1)
        val cancelled = CaptureClientFixture(coordinator,CaptureOwner.Page)
        val cancelledId = cancelled.begin(source=CaptureSource.BrowserStream)
        val audio = coordinator.command(cancelled.request("PrepareSend",cancelledId).put("resourceStopped",true)).getJSONObject("capture")
        cancelled.upload(audio.getString("ticket"),fixtureWav())
        cancelled.send("Discard",cancelledId)
        check(runCatching { cancelled.send("CommitSend",cancelledId) }.exceptionOrNull()?.message == "Cancelled")
        work.drain(); check(sent.size == 1)
        val wrongEpoch = cancelled.request("Discard",cancelledId).put("epoch",UUID.randomUUID().toString())
        check(runCatching { coordinator.command(wrongEpoch) }.exceptionOrNull()?.message == "EpochChanged")
        // Recording has no time limit: it ends only when the user submits or cancels.
        val long = CaptureClientFixture(coordinator)
        val longId = long.begin(); work.drain()
        repeat(400) { now += 3_000; long.state(longId) }
        coordinator.expire()
        check(long.state(longId).getString("state") == "Recording") { "a twenty-minute recording was ended by the clock" }
        long.send("Discard",longId); work.drain()
        println("PASS capture/v2 ownership, pending startup cancellation, commit races, idempotency, lease expiry, delayed uploads and closed-owner receipts")
    } finally { coordinator.close(); work.drain() }
    verifyCaptureProcessRelease()
}

private fun verifyCaptureOutputYield() {
    val work = CaptureWork()
    var now = 100L
    var opened = 0
    // Contract test that drives the production class directly because the class has no plugin-facing factory; changing the constructor must change this test.
    val coordinator = CaptureCoordinator(
        openHost = { opened++; object : CaptureRecording {
            override fun awaitReady() = true
            override fun release(): ByteArray = fixtureWav()
        } },
        submit = {}, clock = { now }, worker = work,
        yieldOutput = { now += CaptureCoordinator.YIELD_MS },
        yieldExecutor = Executor { it.run() })
    try {
        val pet = CaptureClientFixture(coordinator)
        val start = System.nanoTime()
        val id = pet.begin()
        val elapsed = (System.nanoTime()-start)/1_000_000
        check(elapsed < 300) { "Begin waited $elapsed ms for the speaker stop" }
        work.drain()
        check(opened == 1)
        check(pet.state(id).getString("state") == "Recording")
        pet.send("Discard",id); work.drain()
        println("PASS Begin returns before a 3 s speaker stop and the capture still reaches Recording")
    } finally { coordinator.close(); work.drain() }
}

private fun verifyCaptureYieldDeadline() {
    val worker = Executors.newSingleThreadExecutor { Thread(it,"capture-test-worker").apply { isDaemon=true } }
    val yields = Executors.newCachedThreadPool { Thread(it,"capture-test-yield").apply { isDaemon=true } }
    val now = AtomicLong(100L)
    val calls = AtomicInteger(0)
    val started = CountDownLatch(1)
    val opened = AtomicInteger(0)
    // Contract test that drives the production class directly because the class has no plugin-facing factory; changing the constructor must change this test.
    val coordinator = CaptureCoordinator(
        openHost = { opened.incrementAndGet(); object : CaptureRecording {
            override fun awaitReady() = true
            override fun release(): ByteArray = fixtureWav()
        } },
        submit = {}, clock = { now.get() }, worker = worker,
        yieldOutput = { if (calls.getAndIncrement() == 0) { started.countDown(); CountDownLatch(1).await() } },
        yieldExecutor = yields)
    try {
        val pet = CaptureClientFixture(coordinator)
        val first = UUID.randomUUID().toString()
        val begin = pet.request("Begin",first).put("source","HostMicrophone").put("purpose","Chat")
        coordinator.command(begin)
        check(started.await(2,TimeUnit.SECONDS)) { "the speaker stop never started" }
        now.addAndGet(CaptureCoordinator.RESERVATION_MS+1)
        coordinator.expire()
        // The lease lapsed with the reservation, so read the closed owner's receipt instead of renewing it.
        val failed = coordinator.command(pet.request("GetReceipt").put("receiptFor",begin.getString("commandId")))
            .getJSONObject("capture")
        check(failed.getString("state") == "Released")
        check(failed.getString("decision") == "Discarded")
        check(failed.getString("reason") == "SpeakerBusy") { "unexpected failure ${failed.getString("reason")}" }
        check(failed.getString("error") == "SpeakerBusy")
        // The next press registers a fresh owner and must get the device back.
        val next = CaptureClientFixture(coordinator)
        val second = next.begin()
        val deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline && next.state(second).getString("state") != "Recording") Thread.sleep(10)
        check(next.state(second).getString("state") == "Recording") { "the device did not return after the reservation deadline" }
        check(opened.get() == 1)
        println("PASS a speaker stop that never finishes fails with SpeakerBusy and frees the device for the next Begin")
    } finally { coordinator.close(); worker.shutdownNow(); yields.shutdownNow() }
}

private fun verifyCaptureDiscardDuringYield() {
    val worker = Executors.newSingleThreadExecutor { Thread(it,"capture-test-worker").apply { isDaemon=true } }
    val yields = Executors.newCachedThreadPool { Thread(it,"capture-test-yield").apply { isDaemon=true } }
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    val calls = AtomicInteger(0)
    val opened = AtomicInteger(0)
    // Contract test that drives the production class directly because the class has no plugin-facing factory; changing the constructor must change this test.
    val coordinator = CaptureCoordinator(
        openHost = { opened.incrementAndGet(); object : CaptureRecording {
            override fun awaitReady() = true
            override fun release(): ByteArray = fixtureWav()
        } },
        submit = {}, clock = { System.nanoTime()/1_000_000 }, worker = worker,
        yieldOutput = { if (calls.getAndIncrement() == 0) { started.countDown(); release.await() } },
        yieldExecutor = yields)
    try {
        val pet = CaptureClientFixture(coordinator)
        val id = pet.begin()
        check(started.await(2,TimeUnit.SECONDS)) { "the speaker stop never started" }
        pet.send("Discard",id)
        val discarded = pet.state(id)
        check(discarded.getString("state") == "Released")
        check(discarded.getString("decision") == "Discarded")
        check(discarded.getString("reason") == "UserCancelled")
        release.countDown()
        Thread.sleep(200)
        check(opened.get() == 0) { "a capture discarded during the speaker stop opened the microphone" }
        println("PASS a Discard during the speaker stop releases the reservation and never opens the microphone")
    } finally { release.countDown(); coordinator.close(); worker.shutdownNow(); yields.shutdownNow() }
}

private class HangingStopOutput(private val stopped: CountDownLatch) : SpeechOutput {
    private var next = 0L
    @Volatile private var started = false
    val stopStarted = CountDownLatch(1)
    override fun start(onStart: () -> Unit, onDone: () -> Unit): Long {
        val token = ++next
        started = true
        onStart()
        return token
    }
    override suspend fun send(pcm: ByteArray, token: Long) = true
    override fun finish(token: Long) = Unit
    override fun stop() {
        if (!started) return
        stopStarted.countDown()
        stopped.await()
    }
}

private fun verifyHangingSpeechStopIsForceEnded() {
    val folder = Files.createTempDirectory("capture-hanging-speech").toFile()
    val stopped = CountDownLatch(1)
    val output = HangingStopOutput(stopped)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val cache = TtsCache(File(folder, "tts"))
    val gateway = object : AudioGateway {
        override fun transcribe(apiKey: String, wav: ByteArray) = ""
        override fun synthesize(apiKey: String, text: String, voice: String) = ByteArray(2400)
    }
    val settings = object : SettingsGateway {
        override fun load() = AppSettings(apiKey = "fixture", autoSpeak = true, voice = "stella")
    }
    val speech = SpeechController(settings,
        ReplyStreamer(TtsSynthesizer(gateway, cache), output, scope, diagnosticLog = { null }), cache,
        object : EventSink { override fun emit(event: NativeEvent) = Unit })
    val worker = Executors.newSingleThreadExecutor { Thread(it, "capture-hanging-worker").apply { isDaemon = true } }
    val yields = Executors.newCachedThreadPool { Thread(it, "capture-hanging-yield").apply { isDaemon = true } }
    val now = AtomicLong(100)
    val opened = AtomicInteger(0)
    val forced = AtomicInteger(0)
    // Contract test that drives the production class directly because the class has no plugin-facing factory; changing the constructor must change this test.
    val coordinator = CaptureCoordinator(
        openHost = { opened.incrementAndGet(); object : CaptureRecording {
            override fun awaitReady() = true
            override fun release(): ByteArray = fixtureWav()
        } },
        submit = {}, clock = { now.get() }, worker = worker,
        yieldOutput = { speech.stop(notify = false) },
        forceStopOutput = { forced.incrementAndGet(); stopped.countDown(); true },
        yieldExecutor = yields,
        onRecordingChanged = { _, active -> speech.hold("capture", active) })
    try {
        speech.speak("current", "正在说话")
        check(output.stopStarted.count == 1L) { "speaker stop started before talk key" }
        val pet = CaptureClientFixture(coordinator)
        val id = pet.begin()
        check(output.stopStarted.await(2, TimeUnit.SECONDS)) { "the speaker stop never started" }
        now.addAndGet(CaptureCoordinator.YIELD_MS + 1)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline && forced.get() == 0) Thread.sleep(10)
        check(forced.get() == 1) { "the hanging speaker stop was not force-ended" }
        captureStateIs(pet, id, "Recording")
        check(opened.get() == 1)
        pet.send("Discard", id); captureStateIs(pet, id, "Released")
        val second = pet.begin()
        captureStateIs(pet, second, "Recording")
        check(opened.get() == 2)
        println("PASS a hanging speech stop is force-ended within the yield deadline and the next press records")
    } finally {
        stopped.countDown(); coordinator.close(); worker.shutdownNow(); yields.shutdownNow()
        speech.dispose(); scope.cancel(); folder.deleteRecursively()
    }
}

private fun captureStateIs(client: CaptureClientFixture, id: String, wanted: String, timeoutMs: Long = 2_000): JSONObject {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    var last: JSONObject? = null
    while (System.nanoTime() < deadline) {
        last = runCatching { client.state(id) }.getOrNull()
        if (last?.getString("state") == wanted && (wanted != "Released" || last.getString("decision") != "Undecided")) return last
        Thread.sleep(10)
    }
    error("capture did not reach $wanted; last=$last")
}

private fun verifyCaptureYieldStateMachine() {
    val traces = mutableListOf<List<Pair<String, String>>>()
    fun step(event: String, state: String) = event to state
    fun runScenario(
        clock: AtomicLong = AtomicLong(100),
        openHost: () -> CaptureRecording,
        yieldOutput: () -> Unit = {},
        forceStopOutput: () -> Boolean = { false },
        body: (CaptureCoordinator, CaptureClientFixture, (Long) -> Unit) -> Unit
    ) {
        val worker = Executors.newSingleThreadExecutor { Thread(it, "capture-machine-worker").apply { isDaemon = true } }
        val yields = Executors.newCachedThreadPool { Thread(it, "capture-machine-yield").apply { isDaemon = true } }
        // Contract test that drives the production class directly because the class has no plugin-facing factory; changing the constructor must change this test.
        val coordinator = CaptureCoordinator(openHost, {}, { clock.get() }, worker,
            yieldOutput = yieldOutput, forceStopOutput = forceStopOutput, yieldExecutor = yields)
        try {
            body(coordinator, CaptureClientFixture(coordinator)) { now -> clock.set(now) }
        } finally { coordinator.close(); worker.shutdownNow(); yields.shutdownNow() }
    }
    // CAP01->CAP02->CAP06->CAP08: the ordinary stop completes and the microphone opens only after it.
    run {
        val trace = mutableListOf<Pair<String, String>>()
        val opened = CountDownLatch(1)
        val ready = CountDownLatch(1)
        runScenario(openHost = {
            opened.countDown()
            object : CaptureRecording {
                override fun awaitReady(): Boolean { ready.await(2, TimeUnit.SECONDS); return true }
                override fun release(): ByteArray = fixtureWav()
            }
        }) { coordinator, pet, _ ->
            val id = pet.begin()
            check(pet.state(id).getString("state") == "Opening")
            trace += step("CAP01", "Reserved")
            check(opened.await(2, TimeUnit.SECONDS))
            trace += step("CAP02", "Opening")
            ready.countDown()
            captureStateIs(pet, id, "Recording")
            trace += step("CAP06", "Held")
            coordinator.command(pet.request("PrepareSend", id).put("purpose", "Dictation"))
            check(pet.state(id).getString("purpose") == "Dictation")
            trace += step("CAP14", "Held")
            pet.send("Discard", id)
            captureStateIs(pet, id, "Released")
            trace += step("CAP08", "Free")
        }
        traces += trace
    }
    // CAP03: a yield that does not finish within the deadline is force-ended by handle, then recording starts.
    run {
        val trace = mutableListOf<Pair<String, String>>()
        val now = AtomicLong(100)
        val yieldStarted = CountDownLatch(1)
        val releaseYield = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val opened = CountDownLatch(1)
        val forced = AtomicInteger(0)
        val forceDone = CountDownLatch(1)
        runScenario(clock = now,
            openHost = {
                opened.countDown()
                object : CaptureRecording {
                    override fun awaitReady(): Boolean { ready.await(2, TimeUnit.SECONDS); return true }
                    override fun release(): ByteArray = fixtureWav()
                }
            },
            yieldOutput = { yieldStarted.countDown(); releaseYield.await() },
            forceStopOutput = { forced.incrementAndGet(); forceDone.countDown(); true }) { coordinator, pet, _ ->
            try {
                val id = pet.begin()
                trace += step("CAP01", "Reserved")
                check(yieldStarted.await(2, TimeUnit.SECONDS))
                now.addAndGet(CaptureCoordinator.YIELD_MS + 1)
                check(forceDone.await(2, TimeUnit.SECONDS) && opened.await(2, TimeUnit.SECONDS))
                check(pet.state(id).getString("state") == "Opening")
                check(forced.get() == 1)
                trace += step("CAP03", "Opening")
                ready.countDown()
                captureStateIs(pet, id, "Recording")
                trace += step("CAP06", "Held")
                pet.send("Discard", id)
                captureStateIs(pet, id, "Released")
                trace += step("CAP08", "Free")
            } finally { releaseYield.countDown() }
        }
        traces += trace
    }
    // CAP04: neither the stop nor the forced process exit succeeds; the user-visible reason is SpeakerBusy.
    run {
        val trace = mutableListOf<Pair<String, String>>()
        val now = AtomicLong(100)
        val yieldStarted = CountDownLatch(1)
        val releaseYield = CountDownLatch(1)
        val opened = AtomicInteger(0)
        runScenario(clock = now,
            openHost = { opened.incrementAndGet(); error("microphone must not open") },
            yieldOutput = { yieldStarted.countDown(); releaseYield.await() },
            forceStopOutput = { false }) { _, pet, _ ->
            try {
                val id = pet.begin()
                trace += step("CAP01", "Reserved")
                check(yieldStarted.await(2, TimeUnit.SECONDS))
                now.addAndGet(CaptureCoordinator.YIELD_MS + 1)
                val failed = captureStateIs(pet, id, "Released")
                check(failed.getString("decision") == "Discarded")
                check(failed.getString("reason") == "SpeakerBusy") { "unexpected reason ${failed.getString("reason")}" }
                check(failed.getString("error") == "SpeakerBusy")
                check(opened.get() == 0)
                trace += step("CAP04", "Free")
            } finally { releaseYield.countDown() }
        }
        traces += trace
    }
    // CAP05: the 5 s reservation expires while the speaker is still yielding.
    run {
        val trace = mutableListOf<Pair<String, String>>()
        val now = AtomicLong(100)
        val yieldStarted = CountDownLatch(1)
        val releaseYield = CountDownLatch(1)
        runScenario(clock = now,
            openHost = { error("microphone must not open") },
            yieldOutput = { yieldStarted.countDown(); releaseYield.await() }) { coordinator, pet, _ ->
            try {
                val id = UUID.randomUUID().toString()
                val begin = pet.request("Begin", id).put("source", "HostMicrophone").put("purpose", "Chat")
                coordinator.command(begin)
                trace += step("CAP01", "Reserved")
                check(yieldStarted.await(2, TimeUnit.SECONDS))
                now.addAndGet(CaptureCoordinator.RESERVATION_MS + 1)
                coordinator.expire()
                val failed = coordinator.command(pet.request("GetReceipt").put("receiptFor", begin.getString("commandId")))
                    .getJSONObject("capture")
                check(failed.getString("state") == "Released")
                check(failed.getString("reason") == "SpeakerBusy")
                trace += step("CAP05", "Free")
            } finally { releaseYield.countDown() }
        }
        traces += trace
    }
    // CAP07: the microphone fails to become ready after the speaker has yielded.
    run {
        val trace = mutableListOf<Pair<String, String>>()
        val opened = CountDownLatch(1)
        val ready = CountDownLatch(1)
        runScenario(openHost = {
            opened.countDown()
            object : CaptureRecording {
                override fun awaitReady(): Boolean { ready.await(2, TimeUnit.SECONDS); return false }
                override fun release(): ByteArray = fixtureWav()
            }
        }) { _, pet, _ ->
            val id = pet.begin()
            trace += step("CAP01", "Reserved")
            check(opened.await(2, TimeUnit.SECONDS))
            trace += step("CAP02", "Opening")
            ready.countDown()
            val failed = captureStateIs(pet, id, "Released")
            check(failed.getString("reason") == "OpenFailed")
            trace += step("CAP07", "Free")
        }
        traces += trace
    }
    // CAP09: the owner lease expires while recording; the capture is discarded and released.
    run {
        val trace = mutableListOf<Pair<String, String>>()
        val now = AtomicLong(100)
        val ready = CountDownLatch(1)
        val opened = CountDownLatch(1)
        val released = CountDownLatch(1)
        runScenario(clock = now, openHost = {
            opened.countDown()
            object : CaptureRecording {
                override fun awaitReady(): Boolean { ready.await(2, TimeUnit.SECONDS); return true }
                override fun release(): ByteArray { released.countDown(); return fixtureWav() }
            }
        }) { coordinator, pet, _ ->
            val id = UUID.randomUUID().toString()
            val begin = pet.request("Begin", id).put("source", "HostMicrophone").put("purpose", "Chat")
            coordinator.command(begin)
            trace += step("CAP01", "Reserved")
            check(opened.await(2, TimeUnit.SECONDS))
            trace += step("CAP02", "Opening")
            ready.countDown()
            captureStateIs(pet, id, "Recording")
            trace += step("CAP06", "Held")
            now.addAndGet(CaptureCoordinator.LEASE_MS + 1)
            coordinator.expire()
            check(released.await(2, TimeUnit.SECONDS))
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var final = JSONObject()
            do {
                final = coordinator.command(pet.request("GetReceipt").put("receiptFor", begin.getString("commandId")))
                    .getJSONObject("capture")
                if (final.getString("state") != "Released") Thread.sleep(10)
            } while (final.getString("state") != "Released" && System.nanoTime() < until)
            check(final.getString("state") == "Released")
            check(final.getString("reason") == "LeaseExpired") { "unexpected reason ${final.getString("reason")}" }
            trace += step("CAP09", "Free")
        }
        traces += trace
    }
    // CAP10->CAP13->CAP12: release failure keeps the capture, an unconfirmed force reports again, then confirmed reclaim frees it.
    run {
        val trace = mutableListOf<Pair<String, String>>()
        val now = AtomicLong(100)
        val attempts = AtomicInteger(0)
        val opened = CountDownLatch(1)
        val ready = CountDownLatch(1)
        runScenario(clock = now, openHost = {
            opened.countDown()
            object : CaptureRecording {
                override fun awaitReady(): Boolean { ready.await(2, TimeUnit.SECONDS); return true }
                override fun release(): ByteArray? {
                    if (attempts.getAndIncrement() < 2) error("recording process still alive")
                    return fixtureWav()
                }
            }
        }) { coordinator, pet, _ ->
            val id = pet.begin()
            trace += step("CAP01", "Reserved")
            check(opened.await(2, TimeUnit.SECONDS))
            trace += step("CAP02", "Opening")
            ready.countDown()
            captureStateIs(pet, id, "Recording")
            trace += step("CAP06", "Held")
            pet.send("Discard", id)
            captureStateIs(pet, id, "ReleaseFailed")
            check(pet.state(id).getString("error") == "ResourceReleaseFailed")
            trace += step("CAP10", "ReleaseFailed")
            now.addAndGet(1_000)
            coordinator.expire()
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < until && pet.state(id).getString("error") != "ResourceReleaseUnconfirmed") Thread.sleep(10)
            check(pet.state(id).getString("error") == "ResourceReleaseUnconfirmed")
            trace += step("CAP13", "ReleaseFailed")
            now.addAndGet(1_000)
            coordinator.expire()
            captureStateIs(pet, id, "Released")
            check(pet.holders(coordinator).isEmpty())
            trace += step("CAP12", "Free")
        }
        traces += trace
    }
    // CAP11->CAP12: discarding an opening capture whose release fails also keeps the holder until confirmed reclaim.
    run {
        val trace = mutableListOf<Pair<String, String>>()
        val now = AtomicLong(100)
        val attempts = AtomicInteger(0)
        val opened = CountDownLatch(1)
        val ready = CountDownLatch(1)
        runScenario(clock = now, openHost = {
            opened.countDown()
            object : CaptureRecording {
                override fun awaitReady(): Boolean { ready.await(2, TimeUnit.SECONDS); return false }
                override fun release(): ByteArray? {
                    if (attempts.getAndIncrement() == 0) error("recording process still alive")
                    return fixtureWav()
                }
            }
        }) { coordinator, pet, _ ->
            val id = pet.begin()
            trace += step("CAP01", "Reserved")
            check(opened.await(2, TimeUnit.SECONDS))
            trace += step("CAP02", "Opening")
            ready.countDown()
            captureStateIs(pet, id, "ReleaseFailed")
            check(pet.state(id).getString("error") == "ResourceReleaseFailed")
            trace += step("CAP11", "ReleaseFailed")
            now.addAndGet(1_000)
            coordinator.expire()
            captureStateIs(pet, id, "Released")
            check(pet.holders(coordinator).isEmpty())
            trace += step("CAP12", "Free")
        }
        traces += trace
    }
    val check = ProcessBuilder("node", "capture-session.mjs",
        org.json.JSONArray(traces.map { trace -> org.json.JSONArray(trace.map { (event, state) -> JSONObject().put("event", event).put("state", state) }) }).toString())
        .redirectErrorStream(true).start()
    val output = check.inputStream.bufferedReader().use { it.readText() }
    check(check.waitFor(30, TimeUnit.SECONDS)) { "capture state machine timed out:\n$output" }
    check(check.exitValue() == 0) { "capture state machine exited ${check.exitValue()}:\n$output" }
    println("PASS capture yield state machine CAP01-CAP14")
}

private fun CaptureClientFixture.holders(coordinator: CaptureCoordinator): List<JSONObject> =
    coordinator.renew(owner.getString("ownerId"), JSONObject().put("epoch", owner.getString("epoch"))
        .put("token", owner.getString("token"))).getJSONArray("holders").objects().toList()

private fun verifyCaptureHoldersStartYieldForced() {
    val worker = Executors.newSingleThreadExecutor { Thread(it, "capture-holder-worker").apply { isDaemon = true } }
    val yields = Executors.newCachedThreadPool { Thread(it, "capture-holder-yield").apply { isDaemon = true } }
    val now = AtomicLong(100)
    val yieldStarted = CountDownLatch(1)
    val releaseYield = CountDownLatch(1)
    val opened = CountDownLatch(1)
    val continueOpen = CountDownLatch(1)
    val forced = AtomicInteger(0)
    // Contract test that drives the production class directly because the class has no plugin-facing factory; changing the constructor must change this test.
    val coordinator = CaptureCoordinator(
        openHost = {
            opened.countDown()
            continueOpen.await(2, TimeUnit.SECONDS)
            object : CaptureRecording {
                override fun awaitReady() = true
                override fun release(): ByteArray = fixtureWav()
            }
        },
        submit = {}, clock = { now.get() }, worker = worker,
        yieldOutput = { yieldStarted.countDown(); releaseYield.await(2, TimeUnit.SECONDS) },
        forceStopOutput = { forced.incrementAndGet(); true },
        yieldExecutor = yields)
    try {
        val pet = CaptureClientFixture(coordinator)
        val id = pet.begin()
        // 开始：清单在 Begin 后立即列出占用者、用途和开始时间。
        val startedAt = pet.state(id)
        check(startedAt.getString("ownerId") == pet.owner.getString("ownerId"))
        check(startedAt.getString("ownerKind") == "Pet")
        check(startedAt.getString("source") == "HostMicrophone")
        check(startedAt.getString("purpose") == "Chat")
        check(startedAt.getLong("openedAt") == 100L)
        check(startedAt.getLong("occupiedForMs") == 0L)
        val atStart = pet.holders(coordinator)
        check(atStart.size == 1 && atStart.single().getString("id") == id)
        // 让路：停扬声器期间仍显示同一占用和增长的占用时长。
        check(yieldStarted.await(2, TimeUnit.SECONDS)) { "the speaker yield never started" }
        now.addAndGet(250)
        val yielding = pet.state(id)
        check(yielding.getString("state") == "Opening")
        check(yielding.getString("purpose") == "Chat")
        check(yielding.getLong("occupiedForMs") == 250L)
        val atYield = pet.holders(coordinator)
        check(atYield.size == 1 && atYield.single().getString("id") == id)
        check(atYield.single().getString("ownerId") == pet.owner.getString("ownerId"))
        // 超时强收：强制出口后清单仍是同一起始时间和拥有者，随后释放才清空。
        now.addAndGet(CaptureCoordinator.YIELD_MS + 1)
        check(opened.await(2, TimeUnit.SECONDS)) { "forced stop did not let the microphone open" }
        check(forced.get() == 1)
        val duringForced = pet.holders(coordinator)
        check(duringForced.size == 1 && duringForced.single().getString("id") == id)
        check(duringForced.single().getLong("openedAt") == 100L)
        check(duringForced.single().getLong("occupiedForMs") == 250L + CaptureCoordinator.YIELD_MS + 1)
        continueOpen.countDown()
        captureStateIs(pet, id, "Recording")
        val recording = pet.state(id)
        check(recording.getLong("openedAt") == 100L)
        check(pet.holders(coordinator).single().getString("id") == id)
        pet.send("Discard", id)
        captureStateIs(pet, id, "Released")
        check(pet.holders(coordinator).isEmpty())
        println("PASS capture holder snapshot shows owner, use and duration while starting, yielding and after forced stop")
    } finally {
        releaseYield.countDown(); continueOpen.countDown()
        coordinator.close(); worker.shutdownNow(); yields.shutdownNow()
    }
}

private fun verifyCaptureHoldersReleaseFailure() {
    val work = CaptureWork()
    val now = AtomicLong(100)
    val attempts = AtomicInteger(0)
    var failures = 0
    // Contract test that drives the production class directly because the class has no plugin-facing factory; changing the constructor must change this test.
    val coordinator = CaptureCoordinator(
        openHost = {
            object : CaptureRecording {
                override fun awaitReady() = true
                override fun release(): ByteArray? {
                    if (attempts.getAndIncrement() < failures) error("recording process still alive")
                    return fixtureWav()
                }
            }
        },
        submit = {}, clock = { now.get() }, worker = work)
    try {
        val pet = CaptureClientFixture(coordinator)
        val id = pet.begin()
        work.drain()
        check(pet.state(id).getString("state") == "Recording")
        // 释放失败：保留占用、错误和开始时间，未到兜底时限不强行收回。
        failures = 2
        attempts.set(0)
        pet.send("Discard", id)
        work.drain()
        val failed = pet.state(id)
        check(failed.getString("state") == "ReleaseFailed")
        check(failed.getString("error") == "ResourceReleaseFailed")
        check(failed.getString("ownerId") == pet.owner.getString("ownerId"))
        check(failed.getString("purpose") == "Chat")
        check(failed.getLong("openedAt") == 100L)
        now.addAndGet(400)
        check(pet.state(id).getLong("occupiedForMs") == 400L)
        val failedHolders = pet.holders(coordinator)
        check(failedHolders.size == 1 && failedHolders.single().getString("state") == "ReleaseFailed")
        now.addAndGet(599)
        coordinator.expire(); work.drain()
        check(pet.state(id).getString("state") == "ReleaseFailed")
        check(attempts.get() == 1) { "the release was retried before the fallback deadline" }
        // 兜底时限后第一次强制收回仍确认不了：明确报错，清单继续保留并可在下一次再试。
        now.addAndGet(1)
        coordinator.expire(); work.drain()
        val unconfirmed = pet.state(id)
        check(unconfirmed.getString("state") == "ReleaseFailed")
        check(unconfirmed.getString("error") == "ResourceReleaseUnconfirmed")
        check(attempts.get() == 2)
        val stillHeld = pet.holders(coordinator)
        check(stillHeld.size == 1 && stillHeld.single().getString("error") == "ResourceReleaseUnconfirmed")
        // 下一次兜底时限强制收回确认退出后归还空闲，下一次 Begin 可以重新占用设备。
        now.addAndGet(1_000L)
        coordinator.expire(); work.drain()
        val reclaimed = pet.state(id)
        check(reclaimed.getString("state") == "Released")
        check(reclaimed.getString("decision") == "Discarded")
        check(reclaimed.getString("error") == "")
        check(attempts.get() == 3)
        check(pet.holders(coordinator).isEmpty())
        val next = pet.begin()
        work.drain()
        check(pet.state(next).getString("state") == "Recording")
        pet.send("Discard", next); work.drain()
        check(pet.state(next).getString("state") == "Released")
        println("PASS release failure keeps the holder visible, reports unconfirmed retries and returns the device after confirmed force release")
    } finally { coordinator.close(); work.drain() }
}

private class BlockingStopOutput(private val release: CountDownLatch) : SpeechOutput {
    private var next = 0L
    @Volatile private var started = false
    val stopStarted = CountDownLatch(1)
    override fun start(onStart: () -> Unit, onDone: () -> Unit): Long {
        val token = ++next
        started = true
        onStart()
        return token
    }
    override suspend fun send(pcm: ByteArray, token: Long) = true
    override fun finish(token: Long) = Unit
    override fun stop() {
        if (!started) return
        stopStarted.countDown()
        release.await()
    }
}

private fun verifySpeechStopReleasesControllerLock() {
    val folder = Files.createTempDirectory("capture-blocking-speech-stop").toFile()
    val release = CountDownLatch(1)
    val output = BlockingStopOutput(release)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val cache = TtsCache(File(folder, "tts"))
    val gateway = object : AudioGateway {
        override fun transcribe(apiKey: String, wav: ByteArray) = ""
        override fun synthesize(apiKey: String, text: String, voice: String) = ByteArray(2400)
    }
    val settings = object : SettingsGateway {
        override fun load() = AppSettings(apiKey = "fixture", autoSpeak = true, voice = "stella")
    }
    val speech = SpeechController(settings,
        ReplyStreamer(TtsSynthesizer(gateway, cache), output, scope, diagnosticLog = { null }), cache,
        object : EventSink { override fun emit(event: NativeEvent) = Unit })
    val stopper = Executors.newSingleThreadExecutor { Thread(it, "speech-stop-probe").apply { isDaemon = true } }
    val probe = Executors.newSingleThreadExecutor { Thread(it, "speech-lock-probe").apply { isDaemon = true } }
    try {
        speech.speak("current", "正在说话")
        val stopped = stopper.submit { speech.stop(notify = false) }
        check(output.stopStarted.await(2, TimeUnit.SECONDS)) { "the player stop never started" }
        val held = probe.submit { speech.hold("probe", true) }
        try {
            held.get(500, TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            error("speech.stop held the controller lock while the player stop was blocked")
        }
        probe.submit { speech.hold("probe", false) }.get(500, TimeUnit.MILLISECONDS)
        check(!stopped.isDone)
        release.countDown()
        stopped.get(2, TimeUnit.SECONDS)
        println("PASS speech stop releases the controller lock before waiting for the player")
    } finally {
        release.countDown(); stopper.shutdownNow(); probe.shutdownNow()
        speech.dispose(); scope.cancel(); folder.deleteRecursively()
    }
}

private class PendingSpeechOutput : SpeechOutput {
    private var next = 0L
    @Volatile var sessions = 0
    override fun start(onStart: () -> Unit, onDone: () -> Unit): Long {
        val token = ++next
        sessions++
        onStart()
        return token
    }
    override suspend fun send(pcm: ByteArray, token: Long) = true
    override fun finish(token: Long) = Unit
    override fun stop() = Unit
}

private fun verifyPendingTaskResultWaitsForRecordingStart() {
    val folder = Files.createTempDirectory("capture-pending-speech").toFile()
    val output = PendingSpeechOutput()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val synthesized = CopyOnWriteArrayList<String>()
    val cache = TtsCache(File(folder, "tts"))
    val gateway = object : AudioGateway {
        override fun transcribe(apiKey: String, wav: ByteArray) = ""
        override fun synthesize(apiKey: String, text: String, voice: String): ByteArray {
            synthesized += text
            return ByteArray(2400)
        }
    }
    val settings = object : SettingsGateway {
        override fun load() = AppSettings(apiKey = "fixture", autoSpeak = true, voice = "stella")
    }
    val speech = SpeechController(settings,
        ReplyStreamer(TtsSynthesizer(gateway, cache), output, scope, diagnosticLog = { null }), cache,
        object : EventSink { override fun emit(event: NativeEvent) = Unit })
    val worker = Executors.newSingleThreadExecutor { Thread(it, "capture-pending-worker").apply { isDaemon = true } }
    val yields = Executors.newSingleThreadExecutor { Thread(it, "capture-pending-yield").apply { isDaemon = true } }
    val opening = CountDownLatch(1)
    val continueOpen = CountDownLatch(1)
    val releaseStarted = CountDownLatch(1)
    val continueRelease = CountDownLatch(1)
    // Contract test that drives the production class directly because the class has no plugin-facing factory; changing the constructor must change this test.
    val coordinator = CaptureCoordinator(
        openHost = {
            opening.countDown()
            continueOpen.await()
            object : CaptureRecording {
                override fun awaitReady() = true
                override fun release(): ByteArray { releaseStarted.countDown(); continueRelease.await(); return fixtureWav() }
            }
        },
        submit = {}, worker = worker,
        yieldOutput = { speech.stop(notify = false) },
        yieldExecutor = yields,
        onRecordingChanged = { _, active -> speech.hold("capture", active) })
    try {
        speech.speak("current", "正在说话")
        check(output.sessions == 1 && speech.playingId == "current") { "fixture speech did not start" }
        val pet = CaptureClientFixture(coordinator)
        val id = pet.begin()
        check(opening.await(2, TimeUnit.SECONDS)) { "the microphone open never began" }
        speech.autoReadIfIdle("pending", "待播的结果")
        check(output.sessions == 1) { "a pending task result started speaking before the recording began" }
        check(synthesized.none { it == "待播的结果" }) { "a pending task result was synthesized before the recording began" }
        continueOpen.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline && pet.state(id).getString("state") != "Recording") Thread.sleep(10)
        check(pet.state(id).getString("state") == "Recording") { "the recording did not start" }
        check(output.sessions == 1) { "a pending task result played while the microphone was recording" }
        pet.send("Discard", id)
        check(releaseStarted.await(2, TimeUnit.SECONDS))
        check(output.sessions == 1) { "a pending task result played before the recording resource was released" }
        continueRelease.countDown()
        val releasedBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        val drainBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < releasedBy && pet.state(id).getString("state") != "Released") Thread.sleep(10)
        while (System.nanoTime() < drainBy && output.sessions < 2) Thread.sleep(10)
        check(output.sessions == 2) { "the pending task result was not played after the recording released" }
        val synthesizedBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < synthesizedBy && synthesized.none { it == "待播的结果" }) Thread.sleep(10)
        check(synthesized.count { it == "待播的结果" } == 1) { "pending speech synthesized=$synthesized" }
        println("PASS a pending task result waits through speaker yield and recording, then plays once")
    } finally {
        continueOpen.countDown(); continueRelease.countDown(); coordinator.close(); worker.shutdownNow(); yields.shutdownNow()
        speech.dispose(); scope.cancel(); folder.deleteRecursively()
    }
}

private fun verifyCaptureDiagnosticRelease() {
    val folder = java.nio.file.Files.createTempDirectory("capture-diagnostic").toFile()
    val log = com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(folder)
    val work = CaptureWork()
    var releaseCount = 0
    // Contract test that drives the production class directly because the class has no plugin-facing factory; changing the constructor must change this test.
    val coordinator = CaptureCoordinator({ object : CaptureRecording {
        override fun awaitReady() = true
        override fun release(): ByteArray { releaseCount++; return fixtureWav() }
    } },{},worker=work,diagnostics={log})
    fun rows(capture: String) = log.traceIds().flatMap { trace ->
        log.readTrace(trace).let { events -> (0 until events.length()).map(events::getJSONObject) }
    }.filter { it.getJSONObject("businessRefs").optString("captureId") == capture }
    try {
        val client = CaptureClientFixture(coordinator)
        val id = client.begin()
        client.send("Discard",id)
        check(releaseCount == 0 && rows(id).none { it.getString("eventType")=="device.released" })
        check(rows(id).any { it.getString("eventType")=="cancellation.requested" })
        work.drain()
        check(releaseCount == 1)
        check(rows(id).count { it.getString("eventType")=="device.released" } == 1)
        check(rows(id).count { it.getString("eventType")=="cancellation.observed" } == 1)
        val audio = rows(id).single { it.getString("eventType")=="capture.audio.persisted" }
        val data = JSONObject(log.readEvidence(audio.getJSONObject("dataRef")).toString(Charsets.UTF_8))
        check(log.readEvidence(data.getJSONObject("evidence")).contentEquals(fixtureWav()))
        val page = CaptureClientFixture(coordinator,CaptureOwner.Page)
        val browser = page.begin(source=CaptureSource.BrowserStream)
        page.send("Discard",browser)
        check(rows(browser).none { it.getString("eventType")=="device.released" })
        check(rows(browser).any { it.getString("eventType")=="trace.coverage" })
        println("PASS capture diagnostics distinguish physical release from browser logical ownership and retain original audio")
    } finally { coordinator.close(); work.drain(); log.close(); folder.deleteRecursively() }
}

object CaptureProcessFixture {
    @JvmStatic fun main(args: Array<String>) = WindowsPcm.recordWhileOwned {
        System.out.write(ByteArray(32000)); System.out.flush()
        java.util.concurrent.CountDownLatch(1).await()
    }
}
private fun verifyCaptureProcessRelease() {
    val java = File(System.getProperty("java.home"),"bin/"+if(DesktopRuntime.platform.execution.nativeWorkspacePaths) "java.exe" else "java")
    val process = ProcessBuilder(java.path,"-cp",System.getProperty("java.class.path"),CaptureProcessFixture::class.java.name).start()
    try {
        val capture = ProcessCaptureRecording(process)
        check(capture.awaitReady())
        val bytes = capture.release()
        check(bytes != null && bytes.size >= 6444 && !process.isAlive)
        check(process.waitFor(1,TimeUnit.SECONDS) && process.exitValue() == 0)
        println("PASS actual synthetic recorder process exits before capture release acknowledgement")
    } finally { if(process.isAlive) { process.destroyForcibly(); process.waitFor(5,TimeUnit.SECONDS) } }
}
