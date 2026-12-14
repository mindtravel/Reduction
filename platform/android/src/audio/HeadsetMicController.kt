package com.mindtravel.reduction.platform.android.audio

import android.content.BroadcastReceiver
import android.content.Intent
import android.content.Context
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.mindtravel.reduction.logging.diagnostics.Logs

/** One system communication route, shared by wake listening, hands-free turns and push-to-talk. */
class HeadsetMicController internal constructor(
    private val route: HeadsetRoute,
    private val sessions: AndroidAudioSessionCoordinator? = null,
    private val policy: () -> Boolean = { false },
    private val preferHeadset: () -> Boolean = { false }
) {
    constructor(context: Context) : this(AndroidHeadsetRoute(context))
    constructor(context: Context, sessions: AndroidAudioSessionCoordinator?, devices: AndroidDeviceProviders) :
        this(AndroidHeadsetRoute(context), sessions, devices::phoneOnly, { devices.priority() == RecordingPriority.HEADSET })

    fun wantsHeadset(requested: Boolean) = !policy() && (requested || preferHeadset())

    enum class User { WAKE, TURN, PUSH_TO_TALK }

    private val users = mutableSetOf<User>()
    private var device: Int? = null

    /** Forget a removed endpoint even if a recording still holds its share of the old route. */
    @Synchronized
    fun refreshDevice(): Int? {
        val available = if (policy()) null else route.availableDevice()
        if (device != null && device != available) {
            route.clear()
            sessions?.routeInactive()
            device = null
        }
        return available
    }

    @Synchronized
    fun request(user: User, target: Int? = refreshDevice()): Boolean {
        if (target == null || policy()) {
            release(user)
            return false
        }
        if (device != target) {
            if (device != null) {
                route.clear()
                sessions?.routeInactive()
            }
            device = null
            if (!route.select(target)) return false
            device = target
            if (sessions?.routeActive("headset-$target") == false) {
                route.clear()
                device = null
                return false
            }
        } else {
            sessions?.routeActive("headset-$target")
        }
        users.add(user)
        return true
    }

    @Synchronized
    fun ready(user: User): Boolean = user in users && device?.let(route::selected) == true

    fun start(user: User): Boolean {
        if (!request(user)) return false
        var linked = false
        try {
            linked = awaitReady(user)
            return linked
        } finally {
            if (!linked) release(user)
        }
    }

    /** Called on the recording worker when opening a cold route. A held, ready route returns immediately. */
    fun awaitReady(user: User): Boolean {
        if (ready(user)) return true
        val start = System.nanoTime()
        while (synchronized(this) { user in users } && (System.nanoTime() - start) / 1_000_000 < LINK_LIMIT_MS) {
            Thread.sleep(50)
            if (ready(user)) {
                Logs.add("Headset mic ready for $user after ${(System.nanoTime() - start) / 1_000_000}ms")
                return true
            }
        }
        return false
    }

    @Synchronized
    fun release(user: User) {
        if (users.remove(user) && users.isEmpty() && device != null) {
            route.clear()
            sessions?.routeInactive()
            device = null
        }
    }

    internal companion object {
        /** Reports headset attachment, removal, and completion or loss of a communication route on the main thread. */
        @Suppress("DEPRECATION")
        fun watchHeadsets(context: Context, changed: () -> Unit): () -> Unit {
            val manager = context.getSystemService(AudioManager::class.java) ?: return {}
            val devices = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) = changed()
                override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) = changed()
            }
            manager.registerAudioDeviceCallback(devices, Handler(Looper.getMainLooper()))
            val playback = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: List<android.media.AudioPlaybackConfiguration>) = changed()
            }
            manager.registerAudioPlaybackCallback(playback,Handler(Looper.getMainLooper()))
            val stopWatchingRoute: () -> Unit
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val listener = AudioManager.OnCommunicationDeviceChangedListener { changed() }
                manager.addOnCommunicationDeviceChangedListener(ContextCompat.getMainExecutor(context), listener)
                stopWatchingRoute = { manager.removeOnCommunicationDeviceChangedListener(listener) }
            } else {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) = changed()
                }
                context.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
                stopWatchingRoute = { context.unregisterReceiver(receiver) }
            }
            return {
                manager.unregisterAudioDeviceCallback(devices)
                manager.unregisterAudioPlaybackCallback(playback)
                stopWatchingRoute()
            }
        }

        const val LINK_LIMIT_MS = 2_500L
    }
}

internal interface HeadsetRoute {
    fun availableDevice(): Int?
    fun select(id: Int): Boolean
    fun selected(id: Int): Boolean
    fun clear()
}

private class AndroidHeadsetRoute(private val context: Context) : HeadsetRoute {
    private val manager = context.getSystemService(AudioManager::class.java)

    override fun availableDevice(): Int? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val headsets = manager.availableCommunicationDevices.filter {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            val current = manager.communicationDevice?.id
            (headsets.firstOrNull { it.id == current } ?: headsets.firstOrNull())?.id
        } else {
            val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) + manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            // Legacy SCO selects the Bluetooth headset implicitly. Its media and call ports have different IDs.
            if (devices.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }) 0 else null
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    override fun select(id: Int): Boolean = try {
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            manager.availableCommunicationDevices.firstOrNull { it.id == id }?.let(manager::setCommunicationDevice) == true
        } else {
            manager.startBluetoothSco()
            manager.isBluetoothScoOn = true
            true
        }
        if (!accepted) clear()
        accepted
    } catch (e: RuntimeException) {
        Logs.add("Headset mic route failed: ${e.message}")
        clear()
        false
    }

    @Suppress("DEPRECATION")
    override fun selected(id: Int): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            manager.communicationDevice?.id == id
        } else {
            val state = context.registerReceiver(null, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
            state?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) == AudioManager.SCO_AUDIO_STATE_CONNECTED
        }
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    override fun clear() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                manager.clearCommunicationDevice()
            } else {
                manager.stopBluetoothSco()
                manager.isBluetoothScoOn = false
            }
        } catch (e: RuntimeException) {
            Logs.add("Headset mic route release failed: ${e.message}")
        } finally {
            runCatching { manager.mode = AudioManager.MODE_NORMAL }
        }
    }
}

/** The wake service owns this route for its lifetime, including pauses for recording and replies. */
internal class WakeMicrophone(
    private val headset: HeadsetMicController,
    private val scope: CoroutineScope,
    private val onInput: (Input) -> Unit
) {
    enum class Input { PHONE, CONNECTING, HEADSET }

    var input = Input.PHONE
        private set
    private var target: Int? = null
    private var connecting: Job? = null

    /** Device callbacks and service commands enter on the main thread. */
    fun refresh(preferHeadset: Boolean, resume: Boolean = false) {
        val device = if (headset.wantsHeadset(preferHeadset)) headset.refreshDevice() else null
        val replaced = target != device
        if (replaced || (resume && device != null && connecting == null && !headset.ready(HeadsetMicController.User.WAKE))) {
            connecting?.cancel()
            connecting = null
            headset.release(HeadsetMicController.User.WAKE)
            target = device
            if (device != null && headset.request(HeadsetMicController.User.WAKE, device) && !headset.ready(HeadsetMicController.User.WAKE)) {
                connecting = scope.launch {
                    delay(HeadsetMicController.LINK_LIMIT_MS)
                    connecting = null
                    val ready = headset.ready(HeadsetMicController.User.WAKE)
                    if (!ready) {
                        // Keep the request: the system can finish routing after this timeout.
                        Logs.add("Wake headset mic pending, listening on the phone until the route is ready")
                    }
                    publish(if (ready) Input.HEADSET else Input.PHONE)
                }
            }
        }
        val next = when {
            device != null && headset.ready(HeadsetMicController.User.WAKE) -> {
                connecting?.cancel()
                connecting = null
                Input.HEADSET
            }
            connecting != null -> Input.CONNECTING
            else -> Input.PHONE
        }
        publish(next, replaced && next == Input.HEADSET)
    }

    fun close() {
        connecting?.cancel()
        connecting = null
        target = null
        input = Input.PHONE
        headset.release(HeadsetMicController.User.WAKE)
    }

    private fun publish(next: Input, resume: Boolean = false) {
        if (next == input && !resume) return
        input = next
        onInput(next)
    }
}
