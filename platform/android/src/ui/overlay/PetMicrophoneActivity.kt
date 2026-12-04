package com.mindtravel.reduction.platform.android.ui.overlay

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.widget.TextView
import com.mindtravel.reduction.platform.android.app.AppCore

/** Start the microphone service while this user-initiated window is visible. */
class PetMicrophoneActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private var requested = false
    private var handedOff = false
    private val session get() = intent.getStringExtra(PetMicrophoneService.SESSION).orEmpty()
    private val timeout = Runnable { if (!isFinishing) finish() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (session.isBlank()) { finish(); return }
        setFinishOnTouchOutside(false)
        setContentView(TextView(this).apply {
            text = "正在打开麦克风…"
            val inset = (16 * resources.displayMetrics.density).toInt()
            setPadding(inset, inset, inset, inset)
        })
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || requested || isFinishing) return
        requested = true
        val overlay = AppCore.get(this).petOverlay
        if (!overlay.hasTalkSession(session)) { finish(); return }
        val callback = object : ResultReceiver(main) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                if (isDestroyed || isFinishing) return
                handedOff = resultCode == RESULT_OK
                finish()
            }
        }
        main.postDelayed(timeout, 6000)
        runCatching {
            startForegroundService(Intent(this, PetMicrophoneService::class.java)
                .putExtra(PetMicrophoneService.SESSION,session)
                .putExtra(PetMicrophoneService.CALLBACK,callback))
        }.onFailure { finish() }
    }

    override fun onDestroy() {
        main.removeCallbacks(timeout)
        if (isFinishing && !handedOff && session.isNotEmpty()) AppCore.get(this).petOverlay.interruptTalk(session)
        super.onDestroy()
    }
}
