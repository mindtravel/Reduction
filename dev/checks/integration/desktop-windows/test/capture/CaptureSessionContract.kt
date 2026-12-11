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



import org.json.JSONObject
import java.io.File
import java.util.UUID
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
