package com.mindtravel.reduction.platform.android.ui.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import android.widget.Toast
import com.mindtravel.reduction.platform.android.app.AppCore
import com.mindtravel.reduction.runtime.api.model.ChatImage
import java.io.ByteArrayOutputStream

/** The explicit system grant is consumed once. Release projection before delivering the still. */
class PetCaptureService : Service() {
    companion object {
        const val CONSENT = "projectionConsent"
        private const val CHANNEL = "pet-screen-capture"
    }
    private val handler = Handler(Looper.getMainLooper())
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var projection: MediaProjection? = null
    private var finished = false
    private var token: String? = null
    private val timeout = Runnable { finishCapture(null) }
    private val attachFrames = Runnable {
        if (!finished) runCatching {
            requireNotNull(display).surface = requireNotNull(reader).surface
        }.onFailure { finishCapture(null) }
    }
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() = finishCapture(null)
    }
    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (projection != null || finished) return START_NOT_STICKY
        token = intent?.getStringExtra(PetCaptureActivity.TOKEN)
        if (!AppCore.get(this).petOverlay.hasCapture(token)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        runCatching {
            val notifications = getSystemService(NotificationManager::class.java)
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, "桌宠截屏", NotificationManager.IMPORTANCE_LOW))
            val notice = Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("正在截取一张屏幕图片").build()
            if (Build.VERSION.SDK_INT >= 29) startForeground(8217, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            else startForeground(8217, notice)
            val permission = requireNotNull(intent?.getParcelableExtra<Intent>(CONSENT))
            val source = requireNotNull(getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK, permission))
            projection = source
            source.registerCallback(callback, handler)
            val metrics = DisplayMetrics()
            getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
            val scale = minOf(1.0, 1600.0 / maxOf(metrics.widthPixels, metrics.heightPixels))
            val width = (metrics.widthPixels * scale).toInt().coerceAtLeast(1)
            val height = (metrics.heightPixels * scale).toInt().coerceAtLeast(1)
            val frames = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            reader = frames
            display = requireNotNull(source.createVirtualDisplay("Reduction still", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, handler))
            frames.setOnImageAvailableListener({ images ->
                if (!finished) {
                    val still = runCatching {
                        val frame = images.acquireLatestImage() ?: return@setOnImageAvailableListener
                        frame.use(::encode)
                    }.getOrNull()
                    finishCapture(still)
                }
            }, handler)
            // Attach a fresh surface after both windows leave. Discarding the first callback
            // can stall a still screen because the compositor need not publish another frame.
            val transitionScale = listOf(Settings.Global.WINDOW_ANIMATION_SCALE,Settings.Global.TRANSITION_ANIMATION_SCALE,
                Settings.Global.ANIMATOR_DURATION_SCALE).maxOf { Settings.Global.getFloat(contentResolver,it,1f) }
            // The system consent task can still be animating after our own decor detaches.
            val settle = (resources.getInteger(android.R.integer.config_longAnimTime) * transitionScale.coerceIn(0f,10f)).toLong() + 100
            handler.postDelayed(timeout, 8000 + settle)
            PetCaptureActivity.afterConsentWindowCloses {
                if (!finished) handler.postDelayed(attachFrames,settle)
            }
        }.onFailure { finishCapture(null) }
        return START_NOT_STICKY
    }

    private fun encode(frame: Image): ChatImage {
        val plane = frame.planes.first()
        val paddedWidth = plane.rowStride / plane.pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, frame.height, Bitmap.Config.ARGB_8888)
        // The last row can omit padding; never read beyond the buffer supplied by ImageReader.
        val pixels = plane.buffer
        val complete = java.nio.ByteBuffer.allocateDirect(padded.byteCount)
        complete.put(pixels)
        complete.rewind()
        padded.copyPixelsFromBuffer(complete)
        val still = Bitmap.createBitmap(padded, 0, 0, frame.width, frame.height)
        val bytes = ByteArrayOutputStream()
        try { check(still.compress(Bitmap.CompressFormat.JPEG, 85, bytes)) }
        finally {
            if (still !== padded) still.recycle()
            padded.recycle()
        }
        return ChatImage("截屏.jpg", "image/jpeg", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP))
    }

    private fun release() {
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(attachFrames)
        reader?.setOnImageAvailableListener(null, null)
        display?.release()
        display = null
        reader?.close()
        reader = null
        projection?.unregisterCallback(callback)
        projection?.stop()
        projection = null
    }

    private fun submit(still: ChatImage): Boolean {
        val app = AppCore.get(this)
        return app.petOverlay.deliverScreen(token) { voice ->
            if (voice == null) {
                app.conversation.submit("请查看这张屏幕截图。", "截屏", listOf(still))
            } else {
                val image = org.json.JSONObject()
                    .put("name", still.name)
                    .put("mediaType", still.mediaType)
                    .put("base64", still.base64)
                app.conversation.submitVoice(voice.id, voice.text, org.json.JSONArray().put(image).toString())
            }
        }
    }

    private fun finishCapture(still: ChatImage?) {
        if (finished) return
        finished = true
        release()
        val message = when {
            still == null -> "未取得截屏"
            runCatching { submit(still) }.getOrDefault(false) -> "截屏已发给 Reduction"
            else -> "当前对话无法接收截屏"
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        stopSelf()
    }

    override fun onDestroy() {
        finished = true
        release()
        AppCore.get(this).petOverlay.finishCapture(token)
        super.onDestroy()
    }
}
