package com.mindtravel.reduction.app.desktophost.capture

import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureOwner
import com.mindtravel.reduction.plugin.device.desktopcapture.CapturePurpose
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureRecording
import com.mindtravel.reduction.plugin.device.desktopcapture.StreamingCapture
import com.mindtravel.reduction.plugin.standard.voice.model.DoubaoRealtime
import com.mindtravel.reduction.runtime.api.desktop.CaptureFailure
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import org.json.JSONObject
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
    private val error: (CaptureOwner, String, String) -> Unit,
    private val pcmOf: (ByteArray) -> ByteArray = { com.mindtravel.reduction.data.files.media.WavPcm.parse(it).data }
) : StreamingCapture {

    private class Session(val ownerId: String, val owner: CaptureOwner, val key: String, val listen: DoubaoRealtime.Listen) {
        /** First failure while frames were being sent; later frames fail the same way and are not reported again. */
        @Volatile var streamFailure: String? = null
    }
    private val sessions = ConcurrentHashMap<String, Session>()

    override fun enabled(): Boolean = active()

    override fun open(ownerId: String, owner: CaptureOwner, captureId: String, purpose: CapturePurpose): CaptureRecording {
        val key = credential()
        if (key.isBlank()) throw CaptureFailure("RealtimeCredentialRequired", 422)
        val listen = realtime.listen(key) { finalized, tentative -> partial(owner, finalized, tentative) }
        val session = Session(ownerId, owner, key, listen)
        sessions[captureId] = session
        return try {
            recording { bytes ->
                runCatching { listen.send(bytes) }.onFailure {
                    if (session.streamFailure == null) {
                        val message = it.message ?: "实时语音连接中断"
                        session.streamFailure = message
                        // Not reported yet: the recording goes on and is recognized again at release.
                    }
                }
            }
        } catch (failure: Throwable) {
            sessions.remove(captureId)
            listen.cancel()
            throw failure
        }
    }

    override fun finish(captureId: String, submissionId: String, traceId: String?, purpose: CapturePurpose) =
        finish(captureId, submissionId, traceId, purpose, null)

    override fun finish(captureId: String, submissionId: String, traceId: String?, purpose: CapturePurpose,
                        diagnostic: DiagnosticSpan?) = finish(captureId, submissionId, traceId, purpose, diagnostic, null)

    override fun finish(captureId: String, submissionId: String, traceId: String?, purpose: CapturePurpose,
                        diagnostic: DiagnosticSpan?, audio: ByteArray?) {
        val session = sessions.remove(captureId) ?: return
        diagnostic?.registerSecrets(session.key)
        val record = Record(diagnostic, captureId, submissionId, session.listen)
        try {
            val text = try {
                session.listen.finish()
            } catch (failure: Throwable) {
                val stage = stage(session)
                if (!retryable(session, audio)) {
                    record.failed(stage, failure)
                    throw failure
                }
                // The whole recording is on disk, so the user is not asked to say it again.
                // Once, on a new connection; an empty result is never retried.
                record.retrying(stage, failure)
                try {
                    again(session.key, audio!!)
                } catch (second: Throwable) {
                    record.failed("retry", second)
                    throw second
                }
            }
            if (text.isBlank()) record.done("empty", text) else record.done("ok", text)
            // People speak in runs: have the next connection ready before the next press.
            realtime.prewarm(credential())
            if (text.isBlank()) error(session.owner, captureId, "没有识别到文字")
            else final(session.owner, purpose, captureId, submissionId, text, traceId)
        } catch (failure: Throwable) {
            error(session.owner, captureId, failure.message ?: "实时语音识别失败")
        }
    }

    private fun retryable(session: Session, audio: ByteArray?): Boolean =
        !session.listen.cancelled && audio != null && audio.isNotEmpty()

    private fun again(key: String, audio: ByteArray): String {
        val pcm = pcmOf(audio)
        val listen = realtime.listenFresh(key) { _, _ -> }
        try {
            var offset = 0
            while (offset < pcm.size) {
                val end = minOf(offset + FRAME_BYTES, pcm.size)
                listen.send(pcm.copyOfRange(offset, end))
                offset = end
            }
            return listen.finish()
        } catch (failure: Throwable) {
            listen.cancel()
            throw failure
        }
    }

    /** Where the provider connection broke; with [DoubaoRealtime.Listen.usedSpare] it tells a stale spare from a new connection. */
    private fun stage(session: Session): String = when {
        session.listen.connectFailed -> "open"
        session.streamFailure != null || session.listen.endedBeforeFinish -> "stream"
        else -> "finish"
    }

    /**
     * The same `capture.transcription` / `capture.transcription.failed` pair the whole-recording path
     * writes. Realtime text is not stored, only its length (docs/logging/diagnostics/operation-diagnostics.md).
     */
    private class Record(val span: DiagnosticSpan?, val captureId: String, val submissionId: String,
                         val listen: DoubaoRealtime.Listen) {
        private var first: JSONObject? = null

        fun retrying(stage: String, failure: Throwable) {
            first = JSONObject().put("stage", stage).put("message", failure.message.orEmpty())
        }

        fun done(status: String, text: String) {
            span?.event("capture.transcription", base(status).put("textLength", text.length), "ok")
        }

        fun failed(stage: String, failure: Throwable) {
            val span = span ?: return
            val message = failure.message.orEmpty()
            span.event("capture.transcription", base("failed").put("stage", stage).put("message", message), "failed")
            span.failure("capture.transcription.failed", failure, JSONObject().put("submissionId", submissionId)
                .put("captureId", captureId).put("stage", stage).put("message", message)
                .put("spare", listen.usedSpare).put("spareAgeMs", listen.spareAgeMillis ?: JSONObject.NULL))
        }

        private fun base(status: String) = JSONObject().put("captureId", captureId).put("submissionId", submissionId)
            .put("raw", "").put("text", "").put("status", status).put("provider", "doubao-realtime")
            .put("spare", listen.usedSpare).put("spareAgeMs", listen.spareAgeMillis ?: JSONObject.NULL)
            .put("spareDiscarded", listen.spareDiscarded ?: JSONObject.NULL)
            .put("retried", first != null).put("firstFailure", first ?: JSONObject.NULL)
    }

    private companion object {
        /** 20 ms of 16 kHz mono PCM16, the size the microphone delivers. */
        const val FRAME_BYTES = 640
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
