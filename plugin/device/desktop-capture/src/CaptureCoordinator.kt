package com.mindtravel.reduction.plugin.device.desktopcapture

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.api.desktop.CaptureFailure

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

enum class CaptureOwner { Pet, Page }
enum class CaptureSource { HostMicrophone, BrowserStream, NativeStream }
enum class CapturePurpose { Chat, Dictation, Annotation, Realtime }
enum class CaptureState { Opening, Recording, Finalizing, Released, ReleaseFailed }
sealed interface CaptureDecision {
    data object Undecided : CaptureDecision
    data class Discarded(val reason: String) : CaptureDecision
    data class Submitted(val id: String) : CaptureDecision
}
data class CaptureSubmission(val id: String, val captureId: String, val owner: CaptureOwner,
    val purpose: CapturePurpose, val audio: ByteArray, val diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null)
interface CaptureRecording {
    fun awaitReady(): Boolean
    /** Return only after the process has exited; null means the recording was too short. */
    fun release(): ByteArray?
    /** Force the process to end; true only when its exit is confirmed. */
    fun forceRelease(): Boolean = runCatching { release(); true }.getOrDefault(false)
}

/** The only authority for desktop microphone ownership and transcription admission. */
class CaptureCoordinator(
    private val openHost: (() -> CaptureRecording)?,
    private val submit: (CaptureSubmission) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val worker: Executor = Executors.newCachedThreadPool { Thread(it,"capture-device").apply { isDaemon=true } },
    private val diagnostics: () -> com.mindtravel.reduction.logging.diagnostics.DiagnosticLog? = { com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current },
    private val realtime: DesktopRealtimeCapture? = null,
    private val streaming: StreamingCapture? = null,
    private val yieldOutput: () -> Unit = {},
    private val forceStopOutput: () -> Boolean = { false },
    private val yieldExecutor: Executor = Executors.newCachedThreadPool { Thread(it,"capture-yield").apply { isDaemon=true } },
    private val onRecordingChanged: (CaptureOwner, Boolean) -> Unit = { _, _ -> }
) : AutoCloseable {
    val epoch = UUID.randomUUID().toString()
    private data class Receipt(val digest: String, val capture: String?, val action: String)
    private class Owner(val id: String, val kind: CaptureOwner, val token: String, var expires: Long) {
        var closedAt: Long? = null
        var sequence = 0L
        val receipts = linkedMapOf<String,Receipt>()
        val captures = linkedMapOf<String,Capture>()
        val cancelledIds = mutableSetOf<String>()
    }
    private class Capture(val id: String, val owner: Owner, val source: CaptureSource, var purpose: CapturePurpose, val opened: Long) {
        var state = CaptureState.Opening
        var reportedRecording = false
        var decision: CaptureDecision = CaptureDecision.Undecided
        var recording: CaptureRecording? = null
        var opening = source == CaptureSource.HostMicrophone
        var releasing = false
        var streaming = false
        var audio: ByteArray? = null
        var ticket: String? = null
        var releasedAt = 0L
        var resourceConfirmed = false
        var error = ""
        var diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null
        var cancellationId: String? = null
        var releaseObserved = false
        var reservedUntil = 0L
        var yieldRunning = false
        var microphoneOpening = false
        var reservationExpired = false
        var reclaimAt = 0L
        var reclaiming = false
    }
    private val owners = linkedMapOf<String,Owner>()
    private val submissionTraces = linkedMapOf<String,String>()
    private var occupied: Capture? = null
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it,"capture-lease").apply { isDaemon=true } }
    init { timer.scheduleWithFixedDelay({ runCatching { expire() } },250,250,TimeUnit.MILLISECONDS) }

    @Synchronized fun register(body: JSONObject): JSONObject {
        requireKeys(body,setOf("protocol","ownerId","kind"))
        if (body.opt("protocol") != 2) throw CaptureFailure("ProtocolMismatch",426)
        expire()
        val id = uuid(body,"ownerId")
        if (id in owners) throw CaptureFailure("OwnerAlreadyRegistered")
        if (owners.size >= 128) throw CaptureFailure("TooManyOwners",429)
        val owner = Owner(id,CaptureOwner.valueOf(body.getString("kind")),UUID.randomUUID().toString(),clock()+LEASE_MS)
        owners[id] = owner
        return JSONObject().put("protocol",2).put("epoch",epoch).put("ownerId",id).put("token",owner.token)
            .put("leaseMs",LEASE_MS).put("sources",JSONArray(buildList {
                if (openHost != null) add(CaptureSource.HostMicrophone.name)
                add(CaptureSource.BrowserStream.name)
                if (owner.kind == CaptureOwner.Pet) add(CaptureSource.NativeStream.name)
            }))
    }

    @Synchronized fun renew(id: String, body: JSONObject): JSONObject {
        requireKeys(body,setOf("epoch","token"))
        val owner = authorize(id,body.getString("epoch"),body.getString("token"),true)
        owner.expires = clock()+LEASE_MS
        return ownerSnapshot(owner)
    }

    fun realtimeModels() = realtime?.models() ?: JSONArray()

    @Synchronized fun realtimeCommand(body: JSONObject): JSONObject {
        val owner = authorize(uuid(body,"ownerId"), body.getString("epoch"), body.getString("token"), true)
        if (owner.kind != CaptureOwner.Page) throw CaptureFailure("UnsupportedSource")
        val service = realtime ?: throw CaptureFailure("RealtimeUnavailable")
        return service.command(owner.id, body)
    }

    @Synchronized fun command(body: JSONObject): JSONObject {
        requireKeys(body,setOf("ownerId","epoch","token","commandId","sequence","action","captureId","source","purpose","resourceStopped","receiptFor"))
        val action = body.getString("action")
        if (action !in setOf("Begin","Discard","PrepareSend","CommitSend","CloseOwner","GetReceipt"))
            throw CaptureFailure("UnknownCommand",400)
        val owner = authorize(uuid(body,"ownerId"),body.getString("epoch"),body.getString("token"),false)
        if (action == "GetReceipt") {
            val prior = owner.receipts[uuid(body,"receiptFor")] ?: throw CaptureFailure("ReceiptExpired",410)
            return response(owner,prior)
        }
        val commandId = uuid(body,"commandId")
        val digest = digest(canonical(body))
        owner.receipts[commandId]?.let {
            if (it.digest != digest) throw CaptureFailure("CommandConflict")
            return response(owner,it)
        }
        if (owner.closedAt != null) throw CaptureFailure("OwnerExpired",410)
        val sequence = body.get("sequence")
        if (sequence !is Int && sequence !is Long) throw CaptureFailure("InvalidSequence",400)
        val number = (sequence as Number).toLong()
        if (number <= owner.sequence) throw CaptureFailure("StaleCommand")
        val captureId = if (action == "CloseOwner") null else uuid(body,"captureId")
        val capture = captureId?.let(owner.captures::get)
        when (action) {
            "Begin" -> {
                if (captureId in owner.cancelledIds) throw CaptureFailure("Cancelled")
                if (capture != null) throw CaptureFailure("CaptureAlreadyExists")
                if (occupied != null || owner.captures.values.any { it.decision == CaptureDecision.Undecided }) throw CaptureFailure("Busy")
                if (owner.captures.size >= 128) throw CaptureFailure("OwnerCapacity",429)
                val source = CaptureSource.valueOf(body.getString("source"))
                if (source == CaptureSource.HostMicrophone && openHost == null) throw CaptureFailure("UnsupportedSource")
                val purpose = CapturePurpose.valueOf(body.getString("purpose"))
                if (purpose == CapturePurpose.Realtime && (source != CaptureSource.HostMicrophone ||
                    owner.kind != CaptureOwner.Page || realtime == null)) throw CaptureFailure("UnsupportedSource")
                if ((source == CaptureSource.NativeStream) != (purpose == CapturePurpose.Annotation) ||
                    (source == CaptureSource.NativeStream && owner.kind != CaptureOwner.Pet)) throw CaptureFailure("UnsupportedSource")
                val stream = purpose in setOf(CapturePurpose.Chat, CapturePurpose.Dictation) &&
                    source == CaptureSource.HostMicrophone && streaming?.enabled() == true
                val created = Capture(requireNotNull(captureId),owner,source,purpose,clock())
                created.streaming = stream
                created.reservedUntil = created.opened + RESERVATION_MS
                created.diagnostic = diagnostics()?.span("capture-$epoch-${created.id}", "capture.device",
                    JSONObject().put("captureId",created.id).put("ownerId",owner.id).put("generation",epoch))
                created.diagnostic?.registerSecrets(owner.token)
                created.diagnostic?.event("trace.started",JSONObject().put("profile","device").put("profileVersion",2)
                    .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false)))
                deviceEvent(created,"device.requested",JSONObject().put("source",source.name).put("purpose",purpose.name))
                owner.captures[created.id] = created
                occupied = created
                if (source != CaptureSource.HostMicrophone) created.state = CaptureState.Recording
                reportRecording(created)
                if (source == CaptureSource.HostMicrophone) open(created)
            }
            "Discard" -> {
                if (capture == null) {
                    if (owner.cancelledIds.size >= 128) throw CaptureFailure("OwnerCapacity",429)
                    owner.cancelledIds += requireNotNull(captureId)
                } else {
                    if (capture.decision is CaptureDecision.Submitted) throw CaptureFailure("AlreadySubmitted")
                    discard(capture,"UserCancelled")
                }
            }
            "PrepareSend" -> {
                val current = capture ?: throw CaptureFailure("UnknownCapture",404)
                if (current.source == CaptureSource.NativeStream) throw CaptureFailure("UseAnnotationSubmit")
                requireUndecided(current)
                val requestedPurpose = requestedVoicePurpose(current, body)
                if (current.source == CaptureSource.BrowserStream) {
                    if (body.opt("resourceStopped") != true) throw CaptureFailure("ResourceReleaseUnconfirmed")
                    requestedPurpose?.let { current.purpose = it }
                    current.resourceConfirmed = true
                    current.state = CaptureState.Released
                    current.releasedAt = clock()
                    reportRecording(current)
                    current.ticket = current.ticket ?: UUID.randomUUID().toString()
                    released(current,"client_resource_stop_receipt")
                    if (occupied === current) occupied = null
                } else {
                    if (current.state == CaptureState.Opening) throw CaptureFailure("NotReady")
                    requestedPurpose?.let { current.purpose = it }
                    release(current)
                }
            }
            "CommitSend" -> {
                val current = capture ?: throw CaptureFailure("UnknownCapture",404)
                if (current.source == CaptureSource.NativeStream) throw CaptureFailure("UseAnnotationSubmit")
                if (current.decision !is CaptureDecision.Submitted) {
                    requireUndecided(current)
                    if (current.state != CaptureState.Released || !current.resourceConfirmed) throw CaptureFailure("ResourceReleaseUnconfirmed")
                    val submission = UUID.randomUUID().toString()
                    val diagnostic = current.diagnostic?.child("capture.submission",JSONObject().put("submissionId",submission))
                    val traceId = current.diagnostic?.traceId
                    diagnostic?.event("capture.bound",JSONObject().put("captureId",current.id).put("submissionId",submission))
                    diagnostic?.event("capture.submitted",JSONObject().put("captureId",current.id).put("submissionId",submission))
                    if (traceId != null) {
                        submissionTraces[submission] = traceId
                        while (submissionTraces.size > 512) submissionTraces.remove(submissionTraces.keys.first())
                    }
                    if (current.streaming) {
                        // The provider already holds the audio stream; the WAV is not uploaded or validated.
                        current.decision = CaptureDecision.Submitted(submission)
                        val audio = current.audio
                        current.audio = null
                        val id = current.id
                        val purpose = current.purpose
                        worker.execute { streaming?.finish(id, submission, traceId, purpose, diagnostic, audio) }
                    } else {
                        val audio = current.audio ?: throw CaptureFailure("AudioNotReady")
                        validateWav(audio)
                        if (current.purpose == CapturePurpose.Realtime) requireNotNull(realtime).finish(owner.id,current.id)
                        current.decision = CaptureDecision.Submitted(submission)
                        current.audio = null
                        if (current.purpose != CapturePurpose.Realtime)
                            worker.execute { submit(CaptureSubmission(submission,current.id,owner.kind,current.purpose,audio,diagnostic)) }
                    }
                }
            }
            "CloseOwner" -> closeOwner(owner,"OwnerClosed")
        }
        owner.sequence = number
        val receipt = Receipt(digest,captureId,action)
        owner.receipts[commandId] = receipt
        while (owner.receipts.size > 128) owner.receipts.remove(owner.receipts.keys.first())
        return response(owner,receipt)
    }

    @Synchronized fun upload(ticket: String, ownerId: String, expectedEpoch: String, token: String, bytes: ByteArray): JSONObject {
        val owner = authorize(ownerId,expectedEpoch,token,true)
        val capture = owner.captures.values.singleOrNull { it.ticket == ticket } ?: throw CaptureFailure("UnknownTicket",404)
        requireUndecided(capture)
        if (capture.source != CaptureSource.BrowserStream || capture.state != CaptureState.Released || !capture.resourceConfirmed)
            throw CaptureFailure("ResourceReleaseUnconfirmed")
        validateWav(bytes)
        val previous = capture.audio
        if (previous != null && !previous.contentEquals(bytes)) throw CaptureFailure("AudioConflict")
        capture.audio = bytes.copyOf()
        if (previous == null) capture.diagnostic?.let { trace -> trace.event("capture.audio.persisted",
            JSONObject().put("captureId",capture.id).put("evidence",trace.blob(bytes,"audio/wav","capture.wav"))) }
        return snapshot(capture)
    }

    @Synchronized fun submissionTrace(submissionId: String): String? = submissionTraces[submissionId]

    @Synchronized fun isRecording(kind: CaptureOwner): Boolean = occupied?.let { it.owner.kind == kind && it.state == CaptureState.Recording } == true

    @Synchronized fun revokeAnnotation() {
        occupied?.takeIf { it.purpose == CapturePurpose.Annotation }?.let { discard(it, "PluginDisabled") }
    }

    @Synchronized fun realtimeFailed(ownerId: String, turn: String) {
        val capture = owners[ownerId]?.captures?.get(turn) ?: return
        if (capture.purpose == CapturePurpose.Realtime && capture.decision == CaptureDecision.Undecided)
            discard(capture,"RealtimeFailed")
    }

    @Synchronized fun expire() {
        val now = clock()
        val reserved = occupied
        if (reserved != null && reserved.state == CaptureState.Opening && now >= reserved.reservedUntil) {
            reserved.reservationExpired = true
            if (reserved.yieldRunning && reserved.recording == null) {
                val reason = (reserved.decision as? CaptureDecision.Discarded)?.reason ?: "SpeakerBusy"
                markDiscarded(reserved,reason)
                concludeWithoutResource(reserved,reason)
            } else if (!reserved.microphoneOpening && reserved.recording == null) {
                // The worker has not started a microphone open yet, so the reservation can close cleanly.
                val reason = (reserved.decision as? CaptureDecision.Discarded)?.reason ?: "OpenTimeout"
                markDiscarded(reserved,reason)
                concludeWithoutResource(reserved,reason)
            } else {
                if (reserved.decision == CaptureDecision.Undecided) markDiscarded(reserved,"OpenTimeout")
                // A microphone open already in flight will hand its handle back through the normal release path.
                if (occupied === reserved) occupied = null
            }
        }
        for (owner in owners.values.toList()) {
            if (owner.closedAt == null && now >= owner.expires) closeOwner(owner,"LeaseExpired")
            for (capture in owner.captures.values) {
                if (capture.decision == CaptureDecision.Undecided && capture.releasedAt > 0 && now-capture.releasedAt >= TICKET_MS) discard(capture,"TicketExpired")
                if (capture.state == CaptureState.ReleaseFailed && !capture.reclaiming && now >= capture.reclaimAt) reclaim(capture)
            }
            if (owner.closedAt?.let { now-it >= RECEIPT_MS } == true && owner.captures.values.all { it.state == CaptureState.Released }) owners.remove(owner.id)
        }
    }

    private fun reportRecording(capture: Capture?) {
        if (capture == null) return
        val active = capture.state in setOf(CaptureState.Opening, CaptureState.Recording, CaptureState.Finalizing)
        if (capture.reportedRecording == active) return
        capture.reportedRecording = active
        onRecordingChanged(capture.owner.kind, active)
    }

    private fun authorize(id: String, expectedEpoch: String, token: String, active: Boolean): Owner {
        expire()
        if (expectedEpoch != epoch) throw CaptureFailure("EpochChanged",410)
        val owner = owners[id] ?: throw CaptureFailure("UnknownOwner",410)
        if (!MessageDigest.isEqual(owner.token.toByteArray(),token.toByteArray())) throw CaptureFailure("InvalidOwnerToken",403)
        if (active && owner.closedAt != null) throw CaptureFailure("OwnerExpired",410)
        return owner
    }
    private fun closeOwner(owner: Owner, reason: String) {
        if (owner.closedAt == null) owner.closedAt = clock()
        owner.captures.values.filter { it.decision !is CaptureDecision.Submitted }.forEach { discard(it,reason) }
        realtime?.releaseOwner(owner.id)
        streaming?.releaseOwner(owner.id)
    }
    private fun discard(capture: Capture, reason: String) {
        if (capture.decision is CaptureDecision.Submitted) return
        markDiscarded(capture,reason)
        if (capture.source != CaptureSource.HostMicrophone) {
            capture.state = CaptureState.Released // Only logical ownership: browser track closure may be unknown.
            reportRecording(capture)
            if (capture.resourceConfirmed) released(capture,"client_resource_stop_receipt")
            else capture.diagnostic?.event("trace.coverage",JSONObject().put("stage","resource_release")
                .put("status","not_observed").put("reason","Logical ownership released without a device stop receipt"))
            if (occupied === capture) occupied = null
        } else if (capture.state == CaptureState.Opening && capture.yieldRunning && capture.recording == null) {
            // The speaker is still stopping and no microphone exists yet; never open it for a discarded capture.
            concludeWithoutResource(capture,reason)
        } else release(capture)
    }
    private fun markDiscarded(capture: Capture, reason: String) {
        if (capture.purpose == CapturePurpose.Realtime) realtime?.cancel(capture.owner.id, capture.id)
        if (capture.streaming) streaming?.cancel(capture.id)
        if (capture.cancellationId == null) {
            val id = UUID.randomUUID().toString(); capture.cancellationId = id
            capture.diagnostic?.event("cancellation.requested",JSONObject().put("requestId",id)
                .put("targetSpanId",capture.diagnostic?.spanId).put("reason",reason))
        }
        capture.decision = if (capture.decision is CaptureDecision.Discarded) capture.decision else CaptureDecision.Discarded(reason)
        capture.audio = null
        capture.ticket = null
        reportRecording(capture)
    }
    private fun concludeWithoutResource(capture: Capture, reason: String) {
        // No microphone handle exists, so the reservation can be handed back immediately.
        capture.opening = false
        capture.state = CaptureState.Released
        capture.resourceConfirmed = true
        capture.releasedAt = clock()
        if (reason == "SpeakerBusy" || reason == "OpenTimeout") capture.error = reason
        capture.releaseObserved = true
        released(capture,"opening_cancelled_without_resource")
        reportRecording(capture)
        if (occupied === capture) occupied = null
    }
    private fun failOpening(capture: Capture, reason: String) {
        capture.opening = false
        capture.error = if (reason == "OpenFailed") "MicrophoneUnavailable" else reason
        if (capture.decision == CaptureDecision.Undecided) capture.decision = CaptureDecision.Discarded(reason)
        capture.state = CaptureState.Released
        capture.resourceConfirmed = true
        deviceEvent(capture,"device.failed",JSONObject().put("reason",reason).put("resourceAcquired",false),"failed")
        capture.releaseObserved = true // The failed open is the device lifecycle terminal.
        released(capture,"open_failed_without_resource")
        reportRecording(capture)
        if (occupied === capture) occupied = null
    }
    private fun open(capture: Capture) {
        worker.execute {
            if (capture.source == CaptureSource.HostMicrophone) {
                val failure = stopOutput(capture)
                val proceed = synchronized(this) {
                    capture.yieldRunning = false
                    when {
                        capture.state == CaptureState.Released -> false
                        capture.reservationExpired -> false
                        failure != null -> { failOpening(capture, failure); false }
                        else -> { capture.microphoneOpening = true; true }
                    }
                }
                if (!proceed) return@execute
            }
            val result = runCatching {
                if (capture.streaming) requireNotNull(streaming).open(capture.owner.id,capture.owner.kind,capture.id,capture.purpose)
                else if (capture.purpose == CapturePurpose.Realtime) requireNotNull(realtime).open(capture.owner.id,capture.id)
                else requireNotNull(openHost).invoke()
            }
            synchronized(this) {
                capture.microphoneOpening = false
                capture.opening = false
                result.onFailure { failOpening(capture,(it as? CaptureFailure)?.code ?: "OpenFailed") }
                result.onSuccess { recording ->
                    capture.recording = recording
                    if (capture.decision is CaptureDecision.Discarded || capture.state == CaptureState.Finalizing) release(capture)
                }
            }
            result.onSuccess { recording ->
                val ready = runCatching { recording.awaitReady() }.getOrDefault(false)
                synchronized(this) {
                    if (capture.state == CaptureState.Opening) {
                        if (ready && capture.owner.closedAt == null) {
                            capture.state = CaptureState.Recording
                            deviceEvent(capture,"device.ready",JSONObject().put("observation","capture.awaitReady"))
                            reportRecording(capture)
                        }
                        else discard(capture,"OpenFailed")
                    }
                }
            }
        }
    }
    /**
     * Stops the loudspeaker on its own executor before the microphone opens. A stop that is still
     * running after [YIELD_MS] is followed by one bounded force that ends the playback process
     * handle; only a confirmed exit lets the microphone open.
     */
    private fun stopOutput(capture: Capture): String? {
        val task = FutureTask<Unit> { yieldOutput() }
        synchronized(this) { capture.yieldRunning = true }
        try { yieldExecutor.execute(task) } catch (_: Throwable) { return forcedStop() }
        val start = clock()
        while (true) {
            if (task.isDone) {
                return try { task.get(); null } catch (_: Exception) { forcedStop() }
            }
            val elapsed = clock() - start
            if (elapsed >= YIELD_MS) { task.cancel(true); return forcedStop() }
            try { task.get((YIELD_MS - elapsed).coerceAtMost(25L), TimeUnit.MILLISECONDS) }
            catch (_: java.util.concurrent.TimeoutException) { continue }
            catch (_: java.util.concurrent.CancellationException) { return forcedStop() }
            catch (_: java.util.concurrent.ExecutionException) { return forcedStop() }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); task.cancel(true); return forcedStop() }
            return null
        }
    }

    private fun forcedStop(): String? {
        val task = FutureTask<Boolean> { forceStopOutput() }
        return try {
            yieldExecutor.execute(task)
            if (task.get(FORCE_MS, TimeUnit.MILLISECONDS)) null else "SpeakerBusy"
        } catch (_: java.util.concurrent.TimeoutException) {
            task.cancel(true); "SpeakerBusy"
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); task.cancel(true); "SpeakerBusy"
        } catch (_: Throwable) {
            "SpeakerBusy"
        }
    }
    private fun release(capture: Capture) {
        if (capture.releasing || capture.reclaiming || capture.state == CaptureState.Released) return
        if (capture.state == CaptureState.ReleaseFailed) {
            if (clock() >= capture.reclaimAt) reclaim(capture)
            return
        }
        capture.state = CaptureState.Finalizing
        reportRecording(capture)
        val recording = capture.recording ?: return // A pending open must hand back its handle before ownership is released.
        capture.releasing = true
        worker.execute {
            val result = runCatching { recording.release() }
            synchronized(this) {
                capture.releasing = false
                result.onSuccess { bytes ->
                    capture.recording = null
                    capture.resourceConfirmed = true
                    capture.state = CaptureState.Released
                    capture.releasedAt = clock()
                    reportRecording(capture)
                    bytes?.let { audio -> capture.diagnostic?.let { trace -> trace.event("capture.audio.persisted",
                        JSONObject().put("captureId",capture.id).put("evidence",trace.blob(audio,"audio/wav","capture.wav"))) } }
                    released(capture,"capture.release_returned")
                    if (capture.decision == CaptureDecision.Undecided) {
                        if (bytes == null) {
                            if (capture.streaming) {
                                capture.audio = null
                            } else {
                                if (capture.purpose == CapturePurpose.Realtime) realtime?.cancel(capture.owner.id,capture.id)
                                capture.decision = CaptureDecision.Discarded("EmptyAudio")
                                capture.error = "EmptyAudio"
                            }
                        } else {
                            capture.audio = bytes
                            capture.ticket = UUID.randomUUID().toString()
                        }
                    }
                    if (occupied === capture) occupied = null
                }.onFailure {
                    capture.state = CaptureState.ReleaseFailed
                    capture.error = "ResourceReleaseFailed"
                    capture.reclaimAt = clock() + RELEASE_FALLBACK_MS
                    deviceEvent(capture,"device.failure",JSONObject().put("reason","ResourceReleaseFailed").put("message",it.message)
                        .put("resourceStopped",false),"failed")
                }
            }
        }
    }

    private fun reclaim(capture: Capture) {
        if (capture.reclaiming || capture.state != CaptureState.ReleaseFailed) return
        val recording = capture.recording ?: return
        capture.reclaiming = true
        capture.reclaimAt = clock() + RELEASE_FALLBACK_MS
        worker.execute {
            val confirmed = runCatching { recording.forceRelease() }.getOrDefault(false)
            synchronized(this) {
                capture.reclaiming = false
                if (capture.state != CaptureState.ReleaseFailed) return@synchronized
                if (confirmed) {
                    capture.recording = null
                    capture.resourceConfirmed = true
                    capture.state = CaptureState.Released
                    capture.releasedAt = clock()
                    if (capture.decision == CaptureDecision.Undecided) {
                        if (capture.purpose == CapturePurpose.Realtime) realtime?.cancel(capture.owner.id,capture.id)
                        capture.decision = CaptureDecision.Discarded("ResourceReleaseFailed")
                        capture.error = "ResourceReleaseFailed"
                    } else if (capture.decision is CaptureDecision.Discarded) {
                        capture.error = ""
                    }
                    deviceEvent(capture,"device.reclaimed",JSONObject().put("reason","ResourceReleaseFailed")
                        .put("resourceStopped",true),"ok")
                    released(capture,"capture.force_released")
                    reportRecording(capture)
                    if (occupied === capture) occupied = null
                } else {
                    capture.error = "ResourceReleaseUnconfirmed"
                    capture.reclaimAt = clock() + RELEASE_FALLBACK_MS
                    deviceEvent(capture,"device.failure",JSONObject().put("reason","ResourceReleaseUnconfirmed")
                        .put("resourceStopped",false),"failed")
                }
            }
        }
    }
    private fun requireUndecided(capture: Capture) {
        when(capture.decision) {
            is CaptureDecision.Discarded -> throw CaptureFailure("Cancelled")
            is CaptureDecision.Submitted -> throw CaptureFailure("AlreadySubmitted")
            CaptureDecision.Undecided -> Unit
        }
    }
    /** PrepareSend may settle a held voice turn as Chat or Dictation; all other uses stay fixed. */
    private fun requestedVoicePurpose(capture: Capture, body: JSONObject): CapturePurpose? {
        if (!body.has("purpose")) return null
        val requested = runCatching { CapturePurpose.valueOf(body.optString("purpose")) }.getOrNull()
            ?: throw CaptureFailure("UnsupportedPurpose",400)
        val voice = setOf(CapturePurpose.Chat, CapturePurpose.Dictation)
        if (capture.purpose !in voice || requested !in voice) throw CaptureFailure("PurposeNotChangeable")
        return requested
    }
    private fun deviceEvent(capture: Capture, type: String, data: JSONObject = JSONObject(), outcome: String = "") {
        capture.diagnostic?.event(type,data.put("identity",capture.source.name).put("generation",epoch).put("captureId",capture.id),outcome)
    }
    private fun released(capture: Capture, observation: String) {
        if (!capture.releaseObserved) {
            capture.releaseObserved = true
            deviceEvent(capture,"device.released",JSONObject().put("observation",observation).put("resourceConfirmed",true),"ok")
        }
        capture.cancellationId?.let { id ->
            capture.diagnostic?.event("cancellation.observed",JSONObject().put("requestId",id).put("targetSpanId",capture.diagnostic?.spanId)
                .put("stopped",true).put("effectKnown",true).put("evidence",JSONObject().put("observation",observation)
                    .put("resourceConfirmed",true)),"cancelled")
            capture.cancellationId = null
        }
    }
    private fun response(owner: Owner, receipt: Receipt): JSONObject = ownerSnapshot(owner)
        .put("accepted",true).put("action",receipt.action).apply {
            receipt.capture?.let { id -> put("capture",owner.captures[id]?.let(::snapshot) ?: JSONObject().put("id",id).put("decision","Discarded").put("state","Released")) }
        }
    private fun ownerSnapshot(owner: Owner): JSONObject = JSONObject().put("epoch",epoch).put("ownerId",owner.id)
        .put("closed",owner.closedAt != null).put("released",owner.captures.values.all { it.state == CaptureState.Released })
        .put("captures",JSONArray(owner.captures.values.map(::snapshot)))
        .put("holders",holders())
    /** Every capture still holding the device or waiting for release evidence, through the existing status reply. */
    @Synchronized fun holders(): JSONArray = JSONArray(owners.values.flatMap { it.captures.values }
        .filter { it.state != CaptureState.Released }.map(::snapshot))
    private fun snapshot(capture: Capture): JSONObject = JSONObject().put("id",capture.id).put("state",capture.state.name)
        .put("ownerId",capture.owner.id).put("ownerKind",capture.owner.kind.name)
        .put("source",capture.source.name).put("purpose",capture.purpose.name)
        .put("openedAt",capture.opened).put("occupiedForMs",(clock()-capture.opened).coerceAtLeast(0))
        .put("resourceRelease",if(capture.resourceConfirmed) "Confirmed" else "Unknown")
        .put("error",capture.error).put("ticket",capture.ticket).put("audioReady",capture.audio != null)
        .put("streaming",capture.streaming)
        .apply { when(val decision = capture.decision) {
            CaptureDecision.Undecided -> put("decision","Undecided")
            is CaptureDecision.Discarded -> put("decision","Discarded").put("reason",decision.reason)
            is CaptureDecision.Submitted -> put("decision","Submitted").put("submissionId",decision.id)
        } }
    override fun close() { synchronized(this) { owners.values.forEach { closeOwner(it,"BackendClosed") } }; timer.shutdownNow() }

    companion object {
        const val LEASE_MS = 5_000L
        const val TICKET_MS = 10_000L
        const val RECEIPT_MS = 30_000L
        /** How long the speaker may still be stopping before opening the microphone. */
        const val YIELD_MS = 3_000L
        /** How long a forced speaker stop may take to confirm the playback process exit. */
        const val FORCE_MS = 1_500L
        /** How long a failed recording release keeps its error before a forced reclaim is attempted again. */
        const val RELEASE_FALLBACK_MS = 1_000L
        /** How long an Opening capture keeps its device reservation while it has no microphone yet. */
        const val RESERVATION_MS = 5_000L
        /**
         * A memory guard, not a duration limit: at 16 kHz mono 16-bit this is about 35 minutes.
         * Recording ends only when the user submits or cancels. Raising this needs the upload,
         * validation and transcription paths to stop holding the whole WAV in memory.
         */
        const val MAX_AUDIO_BYTES = 64 * 1024 * 1024
        private fun uuid(body: JSONObject, key: String): String = body.getString(key).also { require(UUID.fromString(it).toString() == it) { "Invalid capture identity" } }
        private fun requireKeys(body: JSONObject, allowed: Set<String>) { require(body.keySet().all { it in allowed }) { "Unknown capture field" } }
        private fun canonical(body: JSONObject): String = body.keySet().sorted().joinToString("\n") { "$it=${body.get(it)}" }
        private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
        fun validateWav(bytes: ByteArray) {
            require(bytes.size in (44+3200)..MAX_AUDIO_BYTES && bytes.copyOfRange(0,4).toString(Charsets.US_ASCII)=="RIFF" &&
                bytes.copyOfRange(8,12).toString(Charsets.US_ASCII)=="WAVE" &&
                bytes.copyOfRange(12,16).toString(Charsets.US_ASCII)=="fmt " &&
                bytes.copyOfRange(36,40).toString(Charsets.US_ASCII)=="data") { "Invalid or oversized capture audio" }
            val header = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            require(header.getInt(4) == bytes.size-8 && header.getInt(16) == 16 && header.getShort(20).toInt() == 1 &&
                header.getShort(22).toInt() == 1 && header.getInt(24) == 16000 && header.getInt(28) == 32000 &&
                header.getShort(32).toInt() == 2 && header.getShort(34).toInt() == 16 &&
                header.getInt(40) == bytes.size-44 && bytes.size % 2 == 0) { "Capture audio must be canonical mono 16 kHz PCM" }
        }
    }
}
