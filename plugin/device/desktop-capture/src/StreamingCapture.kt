package com.mindtravel.reduction.plugin.device.desktopcapture

/**
 * The realtime speech chain's microphone side. It is independent of [DesktopRealtimeCapture]:
 * that one lets a remote model answer, this one only turns a press-to-talk utterance into text.
 * The host supplies the native recording, the provider and where partial/final text goes.
 */
interface StreamingCapture {
    /** True when the voice-service choice is the realtime chain and it has a credential. */
    fun enabled(): Boolean

    /** Starts the microphone and the provider session for [captureId]. */
    fun open(ownerId: String, owner: CaptureOwner, captureId: String, purpose: CapturePurpose): CaptureRecording

    /** Ends the utterance, waits for the provider's final text and hands it to the host. */
    fun finish(captureId: String, submissionId: String, traceId: String?, purpose: CapturePurpose)

    /** [finish] with the submission's diagnostics, so the recognition outcome is recorded like a whole-recording one. */
    fun finish(captureId: String, submissionId: String, traceId: String?, purpose: CapturePurpose,
               diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?) =
        finish(captureId, submissionId, traceId, purpose)

    /** [finish] with the persisted recording, which a provider may recognize once more if its connection broke. */
    fun finish(captureId: String, submissionId: String, traceId: String?, purpose: CapturePurpose,
               diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?, audio: ByteArray?) =
        finish(captureId, submissionId, traceId, purpose, diagnostic)

    fun cancel(captureId: String)

    fun releaseOwner(owner: String)
}
