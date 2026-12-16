package com.mindtravel.reduction.app.desktophost.capture

import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureOwner
import com.mindtravel.reduction.plugin.device.desktopcapture.CapturePurpose
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureRecording
import com.mindtravel.reduction.plugin.device.desktopcapture.StreamingCapture
import com.mindtravel.reduction.plugin.standard.voice.model.DoubaoRealtime
import com.mindtravel.reduction.runtime.api.desktop.CaptureFailure
import java.util.concurrent.ConcurrentHashMap

/**
 * The realtime listen chain. It starts the same native microphone as the rest of the desktop and
 * forwards each frame to Doubao without waiting for the connection: what is said during the
 * handshake is kept and sent first. Partial text is shown while the user speaks, and the final text
 * is handed over on release. It never falls back to the whole-recording ASR path.
 */
internal class DoubaoStreamingCapture(
    private val realtime: DoubaoRealtime,
    private val recording: ((ByteArray) -> Unit) -> CaptureRecording,
    private val active: () -> Boolean,
    private val credential: () -> String,
    private val partial: (CaptureOwner, String, String) -> Unit,
    private val final: (CaptureOwner, CapturePurpose, String, String, String, String?) -> Unit,
    private val error: (CaptureOwner, String, String) -> Unit
) : StreamingCapture {

    private class Session(val ownerId: String, val owner: CaptureOwner, val purpose: CapturePurpose, val listen: DoubaoRealtime.Listen)
    private val sessions = ConcurrentHashMap<String, Session>()

    override fun enabled(): Boolean = active()

    override fun open(ownerId: String, owner: CaptureOwner, captureId: String, purpose: CapturePurpose): CaptureRecording {
        val key = credential()
        if (key.isBlank()) throw CaptureFailure("RealtimeCredentialRequired", 422)
        val listen = realtime.listen(key) { finalized, tentative -> partial(owner, finalized, tentative) }
        sessions[captureId] = Session(ownerId, owner, purpose, listen)
        return try {
            recording { bytes ->
                runCatching { listen.send(bytes) }
                    .onFailure { error(owner, captureId, it.message ?: "实时语音连接中断") }
            }
        } catch (failure: Throwable) {
            sessions.remove(captureId)
            listen.cancel()
            throw failure
        }
    }

    override fun finish(captureId: String, submissionId: String, traceId: String?) {
        val session = sessions.remove(captureId) ?: return
        try {
            val text = session.listen.finish()
            // People speak in runs: have the next connection ready before the next press.
            realtime.prewarm(credential())
            if (text.isBlank()) error(session.owner, captureId, "没有识别到文字")
            else final(session.owner, session.purpose, captureId, submissionId, text, traceId)
        } catch (failure: Throwable) {
            error(session.owner, captureId, failure.message ?: "实时语音识别失败")
        }
    }

    override fun cancel(captureId: String) {
        sessions.remove(captureId)?.listen?.cancel()
    }

    override fun releaseOwner(owner: String) {
        for ((id, session) in sessions.toList()) {
            if (session.ownerId == owner && sessions.remove(id, session)) session.listen.cancel()
        }
    }
}
