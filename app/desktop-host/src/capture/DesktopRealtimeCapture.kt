package com.mindtravel.reduction.app.desktophost.capture

import com.mindtravel.reduction.runtime.api.desktop.CaptureFailure

import com.mindtravel.reduction.runtime.api.audio.MicrophoneAccess
import com.mindtravel.reduction.runtime.api.audio.PcmInput
import com.mindtravel.reduction.plugin.standard.voice.realtime.RealtimeModel
import com.mindtravel.reduction.plugin.standard.voice.realtime.RealtimeVoiceCatalog
import com.mindtravel.reduction.plugin.standard.voice.realtime.RealtimeVoiceSession
import com.mindtravel.reduction.plugin.standard.voice.realtime.VoiceModelSelection
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.ExecutionException

/** Owns the selected duplex session on the same serial executor as its provider callbacks. */
internal class DesktopRealtimeCapture(
    private val ownerThread: ExecutorService,
    catalog: RealtimeVoiceCatalog,
    private val input: CaptureFrameInput,
    private val openRecording: ((ByteArray) -> Unit) -> CaptureRecording,
    private val releaseFailedCapture: (String,String) -> Unit = { _,_ -> }
) {
    private val picker = VoiceModelSelection(catalog)
    private var owner: String? = null
    private var failedPage: String? = null
    private var session: RealtimeVoiceSession? = null
    private var capture: String? = null
    private fun <T> serialized(block: () -> T): T = try { ownerThread.submit<T>(block).get() }
        catch (e: ExecutionException) { throw e.cause ?: e }

    fun models() = JSONArray(picker.models.map { (id, label) ->
        JSONObject().put("provider",id.providerId).put("model",id.modelId).put("label",label)
    })

    fun command(page: String, request: JSONObject): JSONObject = serialized {
        if (owner != null && owner != page) throw CaptureFailure("RealtimeBusy")
        when (request.getString("action")) {
            "select" -> {
                if (capture != null) throw CaptureFailure("Busy")
                val next = RealtimeModel(request.getString("provider"), request.getString("model"))
                if (next !in picker.models) throw CaptureFailure("RealtimeUnavailable")
                if (next != picker.selected || session == null) {
                    picker.select(next)
                    try {
                        failedPage = null
                        session = picker.sessionForNextTurn(request.optString("credential").takeIf(String::isNotBlank))
                        owner = page
                    } catch (e: Exception) { closeSession(); throw e }
                }
            }
            "interrupt" -> if (owner == page) session?.interrupt()
            "close" -> if (owner == page) closeSession()
            "status" -> Unit
            else -> throw CaptureFailure("UnknownCommand",400)
        }
        JSONObject().put("ready", owner == page && session?.isReady == true)
            .put("failed", failedPage == page || owner == page && session?.isFailed == true)
    }

    fun open(page: String, turn: String): CaptureRecording {
        serialized {
            if (owner != page || capture != null || session?.beginTurn(turn) != true) throw CaptureFailure("RealtimeNotReady")
            capture = turn
        }
        try {
            return openRecording { bytes -> serialized { if (owner == page && capture == turn) input.accept(bytes) } }
        } catch (failure: Exception) {
            cancel(page,turn)
            throw failure
        }
    }

    fun finish(page: String, turn: String) = serialized {
        check(owner == page && capture == turn) { "Realtime capture expired" }
        session!!.finishTurn(turn)
        capture = null
    }

    fun cancel(page: String, turn: String) = serialized {
        if (owner == page && capture == turn) {
            session?.cancelTurn(turn)
            capture = null
        }
    }

    fun releaseOwner(page: String) = serialized { if (owner == page) closeSession() }

    /** Called on the voice executor by the device observer. */
    fun providerFailed() {
        if (session?.isFailed == true) deviceFailed()
    }

    fun deviceFailed() {
        val page = owner
        val turn = capture
        closeSession()
        failedPage = page
        if (page != null && turn != null) releaseFailedCapture(page,turn)
    }

    private fun closeSession() {
        picker.close()
        session = null
        capture = null
        owner = null
    }
}

/** The coordinator owns the microphone process. This adapter consumes its little-endian mono frames. */
internal class CaptureFrameInput : PcmInput {
    private var sink: ((ShortArray) -> Unit)? = null
    private var pending = -1
    override fun access(route: PcmInput.Route) = MicrophoneAccess.AVAILABLE
    override fun isRunning() = sink != null
    override fun start(route: PcmInput.Route, onFrame: (ShortArray) -> Unit, onFailure: (String) -> Unit): Boolean {
        if (sink != null) return false
        pending = -1
        sink = onFrame
        return true
    }
    fun accept(bytes: ByteArray) {
        val deliver = sink ?: return
        val frames = ShortArray((bytes.size + if (pending >= 0) 1 else 0) / 2)
        var index = 0
        for (byte in bytes) {
            if (pending < 0) pending = byte.toInt() and 255 else {
                frames[index++] = (pending or (byte.toInt() shl 8)).toShort()
                pending = -1
            }
        }
        if (frames.isNotEmpty()) deliver(frames)
    }
    override fun stop() { sink = null; pending = -1 }
    override fun requestStop() = stop()
    override fun cancel() = stop()
}
