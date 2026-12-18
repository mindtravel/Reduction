package com.mindtravel.reduction.platform.android

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import com.mindtravel.reduction.platform.android.app.AppCore
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Owner
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Resource
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.State
import com.mindtravel.reduction.platform.android.audio.WavRecorder
import com.mindtravel.reduction.runtime.api.audio.PcmInput

/** Disposable emulator only. Real AudioRecord, no keyword model, no speech submission. */
class ManualInputInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        val run = runCatching {
            val ctx = targetContext
            check(com.mindtravel.reduction.BuildConfig.DEBUG && android.os.Build.MODEL.contains("sdk", true))
            val screen = startActivitySync(Intent().setClassName(ctx,
                "com.mindtravel.reduction.platform.android.ui.activity.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val app = AppCore.get(ctx)
            val settings = app.settingsRepository
            val original = settings.load().wakeWordEnabled
            check(!original) { "Use a fresh emulator" }
            settings.update { it.copy(wakeWordEnabled = true) }
            check(settings.load().wakeWordEnabled)
            settings.update { it.copy(wakeWordEnabled = false) }
            check(!settings.load().wakeWordEnabled)
            result.putBoolean("settingsRoundTrip", true)
            val audio = app.audioSessions
            val recorder = WavRecorder(app.microphone(Owner.PUSH_TO_TALK), sessions = audio)
            val manager = ctx.getSystemService(AudioManager::class.java)
            val wake = app.microphone(Owner.WAKE)
            fun waitFor(owner: Owner) {
                repeat(100) {
                    val state = audio.snapshot()[Resource.INPUT]
                    if (state.intent?.owner == owner && state.state == State.ACTIVE) return
                    Thread.sleep(80)
                }
                error("No active input for $owner")
            }
            fun listen() {
                check(wake.start(PcmInput.Route.DEFAULT, {}, {}))
            }
            fun record() {
                check(recorder.startRecording())
                waitFor(Owner.PUSH_TO_TALK)
                Thread.sleep(500)
                check(recorder.isRecording())
                check(manager.activeRecordingConfigurations.size == 1)
                recorder.cancelRecording()
                check(!audio.manualActive)
                check((recorder.capturedAudio()?.size ?: 0) > 44)
            }
            try {
                record()
                result.putBoolean("manual", true)
                listen()
                waitFor(Owner.WAKE)
                audio.onManualInput = { active -> if (active) wake.stop() else listen() }
                repeat(3) {
                    record()
                    waitFor(Owner.WAKE)
                    result.putInt("handovers", it + 1)
                }
            } finally {
                audio.onManualInput = null
                recorder.cancelRecording()
                wake.stop()
                runOnMainSync { screen.finish() }
            }
            check(manager.activeRecordingConfigurations.isEmpty())
            result.putBoolean("released", true)
        }
        run.exceptionOrNull()?.let { result.putString("failure", it.stackTraceToString().take(720)) }
        finish(if (run.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
    }
}
