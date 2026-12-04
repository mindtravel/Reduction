package com.mindtravel.reduction.platform.android.ui.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.ResultReceiver
import com.mindtravel.reduction.platform.android.app.AppCore
import com.mindtravel.reduction.logging.diagnostics.Logs

class PetMicrophoneService : Service() {
    companion object {
        const val SESSION = "petRecordingSession"
        const val CALLBACK = "petRecordingCallback"
        private const val CHANNEL = "pet-microphone"
        private const val CANCEL = "cancelPetRecording"
        private const val NOTICE = 8218
    }

    private var active: String? = null
    private var latestStart = 0
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val deadline = Runnable { active?.let(overlay::interruptTalk) }
    private val overlay get() = AppCore.get(this).petOverlay
    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStart = startId
        val id = intent?.getStringExtra(SESSION).orEmpty()
        if (intent?.action == CANCEL) {
            if (active == id) overlay.interruptTalk(id)
            if (active == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        val callback = intent?.getParcelableExtra<ResultReceiver>(CALLBACK)
        if (active==id && id.isNotEmpty()) {
            callback?.send(Activity.RESULT_OK,null)
            return START_NOT_STICKY
        }
        if (active!=null || id.isBlank() || !overlay.hasTalkSession(id)) {
            callback?.send(Activity.RESULT_CANCELED,null)
            if (active==null) stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL,"桌宠录音",NotificationManager.IMPORTANCE_LOW))
            val cancel = PendingIntent.getService(this,0,Intent(this,PetMicrophoneService::class.java)
                .setAction(CANCEL).setData(Uri.fromParts("reduction-recording",id,null)).putExtra(SESSION,id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notice = Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("桌宠正在录音").setContentText("点桌宠停止，点上方「取消录音」丢弃")
                .setOngoing(true).addAction(android.R.drawable.ic_menu_close_clear_cancel,"取消",cancel).build()
            if (Build.VERSION.SDK_INT >= 30) startForeground(NOTICE,notice,ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(NOTICE,notice)
            active=id
            val started=overlay.startForegroundTalk(id) { release(id) }
            callback?.send(if(started) Activity.RESULT_OK else Activity.RESULT_CANCELED,null)
            if(started) main.postDelayed(deadline,65000) else release(id)
        } catch(e:RuntimeException) {
            Logs.add("Pet microphone start failed: "+e.javaClass.simpleName)
            callback?.send(Activity.RESULT_CANCELED,null)
            overlay.interruptTalk(id)
            release(id)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun release(id:String) {
        if(active!=id)return
        active=null
        main.removeCallbacks(deadline)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(latestStart)
    }
    override fun onDestroy() {
        val id=active
        main.removeCallbacks(deadline)
        active=null
        if(id!=null)overlay.interruptTalk(id)
        super.onDestroy()
    }
}
