package com.mindtravel.reduction.platform.android.voice.wake

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.mindtravel.reduction.platform.android.app.AppCore
import com.mindtravel.reduction.platform.android.audio.WakeMicrophone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import android.os.Handler
import android.os.Looper
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy
import com.mindtravel.reduction.platform.android.audio.HeadsetMicController
import com.mindtravel.reduction.platform.android.audio.WarmHeadsetInput
import java.util.concurrent.Executors
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.platform.android.model.wake.KeywordSpotterModel
import com.mindtravel.reduction.platform.android.ui.activity.EXTRA_OPEN_FULL_APP

class WakeWordService : Service() {

    companion object {
        private const val CHANNEL_ID = "wake_word"
        private const val NOTIFICATION_ID = 4101
        private const val ACTION_START = "com.mindtravel.reduction.START_WAKE"
        private const val ACTION_PAUSE = "com.mindtravel.reduction.PAUSE_WAKE"
        private const val ACTION_RESUME = "com.mindtravel.reduction.RESUME_WAKE"
        private const val ACTION_RESTART = "com.mindtravel.reduction.RESTART_WAKE"
        private const val ACTION_STOP = "com.mindtravel.reduction.STOP_WAKE"

        @Volatile
        var isRunning = false
            private set

        /**
         * The service is running but hears nothing: the system gives a service it restarted
         * in the background no microphone. Bringing the app to the front and restarting the
         * listener from there gets the microphone back.
         */
        @Volatile
        var deaf = false
            private set

        /** Stops and starts the listener. Call while the app is in the foreground. */
        fun restartListening(context: Context) {
            if (!isRunning) return
            runCatching {
                context.startService(
                    Intent(context, WakeWordService::class.java).setAction(ACTION_RESTART)
                )
            }
        }

        private const val ACTION_REFRESH_ROUTE = "com.mindtravel.reduction.REFRESH_WAKE_ROUTE"

        fun refreshHeadset(context: Context) {
            if (isRunning) context.startService(Intent(context, WakeWordService::class.java).setAction(ACTION_REFRESH_ROUTE))
        }

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, WakeWordService::class.java).setAction(ACTION_START)
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WakeWordService::class.java))
        }

        fun pause(context: Context) {
            if (!isRunning) return
            runCatching {
                context.startService(
                    Intent(context, WakeWordService::class.java).setAction(ACTION_PAUSE)
                )
            }
        }

        fun resume(context: Context) {
            if (!isRunning) {
                start(context)
                return
            }
            runCatching {
                context.startService(
                    Intent(context, WakeWordService::class.java).setAction(ACTION_RESUME)
                )
            }
        }
    }

    private var listeningPhrase = "Hi Reduction"
    @Volatile private var detector: WakeWordDetector? = null

    private val main = Handler(Looper.getMainLooper())
    private val routeWorker = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val route by lazy { WakeMicrophone(AppCore.get(this).headsetMic, scope, ::switchCapture) }
    private var unwatch: (() -> Unit)? = null
    private val settings by lazy { com.mindtravel.reduction.platform.android.app.AppCore.get(this).settingsRepository }
    private var paused = false
    private var started = false
    @Volatile private var destroyed = false
    private var changingRoute = false
    private var routeGeneration = 0
    private val sessions by lazy { AppCore.get(this).audioSessions }
    private val manualInput: (Boolean) -> Unit = { active ->
        if (active) {
            detector?.stop()
            WarmHeadsetInput.close()
            AppCore.get(this).headsetMic.release(HeadsetMicController.User.WAKE)
        } else main.post {
            if (started && !destroyed && !paused && !sessions.manualActive) {
                ++routeGeneration
                changingRoute = false
                route.close()
                refreshRoute(retry = true)
                if (!changingRoute) startDetector()
            }
        }
    }

    private fun refreshRoute(retry: Boolean = false) {
        if (started && !destroyed && !sessions.manualActive) route.refresh(settings.load().headsetMicEnabled, retry)
    }

    private fun switchCapture(input: WakeMicrophone.Input) {
        changingRoute = true
        val generation = ++routeGeneration
        detector?.stop()
        routeWorker.execute {
            WarmHeadsetInput.close()
            if (!destroyed && !sessions.manualActive && input == WakeMicrophone.Input.HEADSET) WarmHeadsetInput.open(applicationContext, AppCore.get(this).audioSessions)
            main.post {
                if (!destroyed && generation == routeGeneration) {
                    changingRoute = input == WakeMicrophone.Input.CONNECTING
                    if (!paused && !changingRoute) startDetector()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        sessions.onManualInput = manualInput
        isRunning = true
        createChannel()
        unwatch = HeadsetMicController.watchHeadsets(this) { refreshRoute() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A foreground microphone service is a legal capture context even with no visible activity.
        AppCore.get(this).audioSessions.foregroundAllowed = true
        if (intent?.action == ACTION_STOP) {
            settings.update { it.copy(wakeWordEnabled = false) }
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_REFRESH_ROUTE) {
            refreshRoute(retry = true)
            return START_STICKY
        }
        val phrase = settings.load().effectiveWakePhrase
        if (phrase != listeningPhrase) {
            detector?.release()
            detector = null
            listeningPhrase = phrase
        }
        started = true
        paused = intent?.action == ACTION_PAUSE
        when (intent?.action) {
            ACTION_PAUSE -> {
                detector?.stop()
                updateNotification("已唤醒，等待回答")
            }
            ACTION_RESTART -> {
                Logs.add("Wake word listener restarted from the foreground")
                detector?.stop()
                startForegroundCompat(buildNotification("正在监听“$listeningPhrase”"))
            }
            ACTION_RESUME -> {
                startForegroundCompat(buildNotification("正在监听“$listeningPhrase”"))
            }
            else -> {
                startForegroundCompat(buildNotification("正在启动唤醒词…"))
            }
        }
        refreshRoute(retry = intent?.action == ACTION_RESUME || intent?.action == ACTION_RESTART)
        if (!paused && !changingRoute) startDetector()
        return START_STICKY
    }

    private fun startDetector() {
        if (sessions.manualActive || destroyed || paused) return
        updateNotification("正在监听“$listeningPhrase”")
        val current = detector ?: WakeWordDetector(
            capture = AppCore.get(this).microphone(AudioSessionPolicy.Owner.WAKE),
            phrase = listeningPhrase,
            model = KeywordSpotterModel(this, KeywordSpotterModel.Language.ENGLISH),
            onWake = {
                WakeWordBus.onWake()
                updateNotification("已唤醒，正在打开 Reduction…")
                launchApp()
            },
            onClip = { wav, keyword -> WakeWordBus.clipSink?.invoke(wav, keyword) },
            onListening = {
                deaf = false
                updateNotification("正在监听“$listeningPhrase”")
            },
            onDeaf = { nowDeaf ->
                deaf = nowDeaf
                updateNotification(if (nowDeaf) "麦克风被系统收回，点此恢复监听" else "正在监听“$listeningPhrase”")
            },
            onError = { message ->
                Logs.add("Wake word error: $message")
                updateNotification(message)
            }
        ).also { detector = it }
        current.start()
    }

    private fun launchApp() {
        val intent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            putExtra(EXTRA_OPEN_FULL_APP, true)
        } ?: return
        runCatching { startActivity(intent) }
            .onSuccess {
                Logs.add("Wake launch requested")
                updateNotification("已唤醒，等待回答")
            }
            .onFailure {
                Logs.add("Wake launch blocked: ${it.message}")
                updateNotification("已唤醒，点此打开 Reduction")
            }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "语音唤醒",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "常驻监听“$listeningPhrase”"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(packageName)
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Reduction")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "停止监听", stopIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        destroyed = true
        if (sessions.onManualInput === manualInput) sessions.onManualInput = null
        unwatch?.invoke()
        scope.cancel()
        route.close()
        detector?.release()
        routeWorker.execute { WarmHeadsetInput.close() }
        routeWorker.shutdown()
        detector = null
        isRunning = false
        deaf = false
        Logs.add("Wake word service destroyed")
        super.onDestroy()
    }
}
