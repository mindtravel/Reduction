package com.mindtravel.reduction.platform.android.voice

import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.host.PermissionHost

/** Push-to-talk recording, guarded by the microphone permission. */
class RecordingController(
    private val host: PermissionHost,
    private val pushToTalk: PushToTalkSession,
    private val emitter: EventSink
) {
    fun hasMicPermission(): Boolean = host.hasMicPermission()

    fun requestMicPermission() {
        host.requestMicPermission { granted ->
            emitter.onMicPermission(granted)
        }
    }

    fun startRecording(id: String) {
        if (!host.hasMicPermission()) {
            host.requestMicPermission { granted ->
                if (granted) {
                    startRecording(id)
                } else {
                    emitter.onMicPermission(false)
                    emitter.onError(id, "需要麦克风权限")
                }
            }
            return
        }
        pushToTalk.start(id)
    }

    fun startGrantedRecording(id: String, captureEnded: () -> Unit): Boolean {
        if (!host.hasMicPermission()) {
            emitter.onError(id,"需要麦克风权限")
            return false
        }
        return pushToTalk.start(id, captureEnded)
    }

    fun stopAndTranscribe(id: String) = pushToTalk.stopAndTranscribe(id)

    fun cancelRecording() = pushToTalk.cancel()
    fun cancelRecording(id: String) = pushToTalk.cancel(id)

    fun cancelActiveRecording() = pushToTalk.cancelActive()

    fun dispose() = pushToTalk.dispose()
}
