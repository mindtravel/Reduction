package com.mindtravel.reduction.feature.voice

import com.mindtravel.reduction.diagnostics.DiagnosticContext
import com.mindtravel.reduction.diagnostics.DiagnosticLog
import org.json.JSONObject
import java.util.UUID

data class SpeechPlaybackFact(val kind: String, val observed: Boolean, val evidence: JSONObject)

/** Optional host observation channel. It does not alter SpeechOutput's playback contract. */
interface SpeechPlaybackFacts {
    fun observePlayback(token: Long, observer: (SpeechPlaybackFact) -> Unit)
}

internal class SpeechDiagnostics(log: DiagnosticLog?, speechOwnerId: String?, voice: String, apiKey: String, parent: DiagnosticContext? = null) {
    val id=UUID.randomUUID().toString()
    private val refs = JSONObject().put("utteranceId",id).putOpt("speechOwnerId",speechOwnerId).put("originKnown",parent != null)
    private val trace = parent?.relatedTrace("speech-$id", "speech", refs, "reply_playback")
        ?: log?.context("speech-$id", "speech", refs)
    private var cancellationId: String?=null
    private var workerEnded=false
    private var playback: SpeechPlaybackFact?=null
    private var failure: Throwable?=null
    private var terminal=false
    init {
        trace?.registerSecrets(apiKey)
        trace?.event("trace.started",JSONObject().put("profile","speech").put("profileVersion",2)
            .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false)))
        trace?.event("speech.requested",fields().put("voice",voice).put("inputMode","stream"))
        if (trace != null) parent?.event("conversation.speech.linked", JSONObject().put("speechTraceId",trace.traceId).put("utteranceId",id))
    }
    fun text(text: String) { trace?.event("speech.text",fields().put("text",text)) }
    fun synthesis(text: String, voice: String, sequence: Int): DiagnosticContext? {
        val requestId=UUID.randomUUID().toString()
        return trace?.child("speech.synthesis",JSONObject().put("requestId",requestId).put("sequence",sequence))?.also {
            it.event("tts.requested",JSONObject().put("requestId",requestId).put("voice",voice).put("text",text))
        }
    }
    fun generated(context: DiagnosticContext?, raw: ByteArray, playbackPcm: ByteArray, source: String): JSONObject? {
        context ?: return null
        val audio=context.blob(playbackPcm,"audio/pcm;rate=24000;channels=1;encoding=s16le","speech-playback.pcm")
        context.event("tts.returned",JSONObject().put("requestId",context.businessRefs.getString("requestId"))
            .put("audioRef",audio).put("rawAudioRef",context.blob(raw,"audio/pcm;rate=24000;channels=1;encoding=s16le","speech-generated.pcm"))
            .put("format","pcm_s16le_24000_mono").put("source",source),"ok")
        return audio
    }
    fun synthesisFailed(context: DiagnosticContext?, error: Throwable) {
        context?.failure("tts.failed",error,JSONObject().put("requestId",context.businessRefs.getString("requestId")))
    }
    fun queued(sequence: Int, audio: JSONObject?, accepted: Boolean) {
        trace?.event("speech.playback.queued",fields().put("sequence",sequence).putOpt("audioRef",audio).put("accepted",accepted))
    }
    @Synchronized fun observation(fact: SpeechPlaybackFact) {
        trace?.event("speech.playback.observed",fields().put("kind",fact.kind).put("observed",fact.observed).put("evidence",fact.evidence))
        if(fact.observed && fact.kind in setOf("completed","stopped","failed")) playback=fact
        finishIfObserved()
    }
    @Synchronized fun cancel() {
        if(terminal || cancellationId!=null)return
        cancellationId=UUID.randomUUID().toString()
        trace?.event("cancellation.requested",JSONObject().put("requestId",cancellationId).put("targetSpanId",trace.spanId))
    }
    @Synchronized fun failed(error: Throwable) { failure=error; trace?.failure("speech.exception",error,fields()) }
    @Synchronized fun workerEnded(cancelled: Boolean) {
        if(workerEnded)return
        workerEnded=true
        trace?.event("speech.worker.ended",fields().put("cancelled",cancelled))
        finishIfObserved()
    }
    private fun finishIfObserved() {
        if(terminal || !workerEnded)return
        val fact=playback ?: return
        val cancellation=cancellationId
        val result=when { failure!=null || fact.kind=="failed" -> "failed"; fact.kind=="completed" -> "finished"; else -> "cancelled" }
        if(result=="cancelled" && cancellation==null)return
        terminal=true
        if(cancellation!=null) trace?.event("cancellation.observed",JSONObject().put("requestId",cancellation)
            .put("targetSpanId",trace.spanId).put("stopped",true).put("effectKnown",true)
            .put("evidence",fact.evidence).put("scope","speech_playback_and_synthesis_worker"),"cancelled")
        val observation=JSONObject().put("status","observed").put("kind",fact.kind)
            .put("evidence",fact.evidence).put("workerEnded",true)
        trace?.event("speech.$result",fields().put("playbackObservation",observation).putOpt("errorType",failure?.javaClass?.name)
            .putOpt("errorMessage",failure?.message),if(result=="finished") "ok" else result)
    }
    private fun fields()=JSONObject().put("utteranceId",id)
}
