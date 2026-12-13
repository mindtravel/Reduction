package com.mindtravel.reduction.platform.android.ui.overlay

import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.view.View
import androidx.core.view.doOnDetach
import java.lang.ref.WeakReference
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.mindtravel.reduction.platform.android.app.AppCore

class PetCaptureActivity : ComponentActivity() {
    companion object {
        const val TOKEN = "captureToken"
        private var closingWindow: WeakReference<View>? = null

        internal fun afterConsentWindowCloses(action: () -> Unit) {
            val view = closingWindow?.get()
            closingWindow = null
            if (view?.isAttachedToWindow == true) view.doOnDetach { action() } else action()
        }
    }

    private var handedOff = false
    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val permission = result.data
        val token = intent.getStringExtra(TOKEN)
        if (result.resultCode == RESULT_OK && permission != null && AppCore.get(this).petOverlay.hasCapture(token)) {
            closingWindow = WeakReference(window.decorView)
            handedOff = runCatching {
                startForegroundService(Intent(this, PetCaptureService::class.java)
                    .putExtra(TOKEN, token)
                    .putExtra(PetCaptureService.CONSENT, permission))
            }.getOrNull() != null
        }
        finishAndRemoveTask()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            val manager = getSystemService(MediaProjectionManager::class.java)
            runCatching { consent.launch(manager.createScreenCaptureIntent()) }.onFailure { finish() }
        }
    }

    override fun onDestroy() {
        if (isFinishing && !handedOff) AppCore.get(this).petOverlay.finishCapture(intent.getStringExtra(TOKEN))
        super.onDestroy()
    }
}
