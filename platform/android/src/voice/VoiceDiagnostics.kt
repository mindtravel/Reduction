package com.mindtravel.reduction.platform.android.voice

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import org.json.JSONObject
import java.util.UUID

/** Observes device facts; recording state and ownership continue to belong to the capture implementation. */
internal class VoiceDiagnostics(private val source: String, private val log: DiagnosticLog? = DiagnosticLog.current) {
    val captureId = UUID.randomUUID().toString()
    private val generation = UUID.randomUUID().toString()
    private val device = log?.span("audio-$captureId", "voice.device", JSONObject().put("captureId",captureId).put("generation",generation))
    val traceId: String get() = device?.traceId.orEmpty()
    var context: DiagnosticSpan? = device
        private set
    private var terminal = false
    private var cancellationId: String? = null
    init {
        device?.event("trace.started",JSONObject().put("profile","device").put("profileVersion",2)
            .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false)))
        event("device.requested")
    }
    @Synchronized fun bind(submissionId: String) {
        if (submissionId.isBlank()) return
        context = device?.child("voice.capture",JSONObject().put("submissionId",submissionId))
        context?.event("capture.bound",JSONObject().put("captureId",captureId).put("submissionId",submissionId))
    }
    fun registerSecret(secret: String) { context?.registerSecrets(secret) }
    @Synchronized fun ready(observation: String) { if (!terminal) event("device.ready",JSONObject().put("observation",observation)) }
    @Synchronized fun failed(reason: String, resourceStopped: Boolean) {
        context?.event("capture.failed",JSONObject().put("captureId",captureId).put("reason",reason).put("resourceStopped",resourceStopped),"failed")
        if (!terminal) {
            event(if(resourceStopped) "device.failed" else "device.failure",JSONObject().put("reason",reason).put("resourceStopped",resourceStopped),"failed")
            terminal=resourceStopped
        }
    }
    @Synchronized fun cancelRequested() {
        if (terminal || cancellationId != null) return
        cancellationId = UUID.randomUUID().toString()
        device?.event("cancellation.requested",JSONObject().put("requestId",cancellationId).put("targetSpanId",device.spanId))
    }
    @Synchronized fun released(stopped: Boolean, observation: String) {
        if (!stopped) {
            event("device.release.pending",JSONObject().put("observation",observation).put("resourceConfirmed",false),"effect_unknown")
            return
        }
        if (!terminal) { event("device.released",JSONObject().put("observation",observation).put("resourceConfirmed",true),"ok"); terminal=true }
        cancellationId?.let { id -> device?.event("cancellation.observed",JSONObject().put("requestId",id).put("targetSpanId",device.spanId)
            .put("stopped",true).put("effectKnown",true).put("evidence",JSONObject().put("observation",observation).put("captureActive",false)),"cancelled") }
        cancellationId=null
    }
    fun audio(wav: ByteArray) { context?.let { it.event("capture.audio.persisted",JSONObject().put("captureId",captureId)
        .put("evidence",it.blob(wav,"audio/wav","recording.wav"))) } }
    private fun event(type: String, data: JSONObject=JSONObject(), outcome: String="") {
        device?.event(type,data.put("identity",source).put("generation",generation).put("captureId",captureId),outcome)
    }
}
