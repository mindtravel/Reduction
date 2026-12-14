package com.mindtravel.reduction.platform.android.audio

import com.mindtravel.reduction.logging.runtimeadapter.span

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.mindtravel.reduction.runtime.api.audio.PcmInput
import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.plugin.standard.tasks.MemoReminders
import com.mindtravel.reduction.platform.android.memo.alarm.MemoAlarms
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore
import org.json.JSONArray
import org.json.JSONObject

internal enum class RecordingPriority(val id:String, val title:String, val description:String) {
    MUSIC("system-recording-priority","音乐优先","播放音乐时用手机麦克风，其余时间沿用原设置"),
    PHONE("phone-recording-priority","手机麦克风优先","始终用手机内置麦克风，不开启耳机通话模式"),
    HEADSET("headset-recording-priority","耳机麦克风优先","语音对话优先用耳机，可能降低音乐音质");

    fun phoneOnly(music:Boolean) = this == PHONE || (this == MUSIC && music)
    companion object { const val GROUP = "recording-priority" }
}

/** Re-resolve physical devices on each capture. AudioDeviceInfo.id is valid only while connected. */
class AndroidDeviceProviders(
    private val context: Context,
    private val packages: CapabilityPackages,
    private val audioSessions: AndroidAudioSessionCoordinator? = null
) {
    private val preferences = context.getSharedPreferences("device-providers",Context.MODE_PRIVATE)
    private val sessions = mutableSetOf<SelectedInput>()
    private var switchingInputs = 0
    private val inputs = linkedMapOf<String, Pair<String, () -> PcmInput>>()
    private val reminders = linkedMapOf<String, Pair<String, () -> MemoReminders>>()
    private val inputKey = "microphone"
    private val reminderKey = "reminder"
    private val audio = context.getSystemService(AudioManager::class.java)
    private val microphones = ConnectedMicrophones()
    private val deviceGeneration = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var connectedSelection: String? = null

    init {
        // AppCore owns the provider for the life of the process.
        audio?.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) { deviceGeneration.incrementAndGet() }
            override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) {
                microphones.forget(removed.mapTo(hashSetOf()) { it.id })
                deviceGeneration.incrementAndGet()
            }
        }, Handler(Looper.getMainLooper()))
    }

    // A connected headset or a preferred input alone does not prove which input is recording.
    fun audioStatus(): JSONObject {
        val manager = checkNotNull(audio)
        val input = audioSessions?.snapshot()?.get(AudioSessionPolicy.Resource.INPUT)
        val active = input?.takeIf { it.state == AudioSessionPolicy.State.ACTIVE }
        val session = active?.handle?.takeIf { it.startsWith("record-") }?.removePrefix("record-")?.toIntOrNull()
        val source = session?.let { id ->
            runCatching { manager.activeRecordingConfigurations.singleOrNull { it.clientAudioSessionId == id }?.audioDevice?.type }.getOrNull()
        }
        return JSONObject().put("generation",deviceGeneration.get())
            .put("bluetooth",manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { isBluetoothAudio(it.type) })
            .put("music",manager.isMusicActive)
            .put("state",input?.state?.name)
            .put("owner",active?.intent?.owner?.name)
            .put("input",when {
                source == null -> null
                source == AudioDeviceInfo.TYPE_BUILTIN_MIC -> "phone"
                isBluetoothAudio(source) -> "bluetooth"
                else -> "external"
            })
    }

    private fun isBluetoothAudio(type: Int) = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || Build.VERSION.SDK_INT >= 31 &&
        (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)

    @Synchronized fun registerMicrophone(id: String, name: String, create: () -> PcmInput) {
        require(id.matches(Regex("host-[a-z0-9-]+")) && id !in inputs && id !in reminders)
        inputs[id] = name to create
    }
    @Synchronized fun registerReminder(id: String, name: String, create: () -> MemoReminders) {
        require(id.matches(Regex("host-[a-z0-9-]+")) && id !in inputs && id !in reminders)
        reminders[id] = name to create
        if (reminderStamp?.first == id) reminderStamp = null
    }
    private fun describe(device: AudioDeviceInfo): ConnectedMicrophones.Port {
        val address = if (Build.VERSION.SDK_INT >= 28) runCatching { device.address }.getOrDefault("") else ""
        return ConnectedMicrophones.Port(device.id, device.type, address)
    }
    private fun physical() = microphones.enumerate(audio?.getDevices(AudioManager.GET_DEVICES_INPUTS).orEmpty().toList(), ::describe)
    private fun selected(group: String): String {
        if (group == RecordingPriority.GROUP) return priority().id
        val connected = if (group == inputKey) connectedSelection else null
        val local = connected ?: preferences.getString(group,"system-$group")!!
        val synced = packages.preferences?.selection(group)
        if (group == inputKey && synced?.startsWith("mic-") == true) return local
        val shared = packages.selected(group,local)
        return if (shared == null || shared == "system-$group" && local.startsWith("mic-")) local else shared
    }
    @Synchronized fun rows(): List<JSONObject> {
        val devices = physical()
        val mic = selected(inputKey)
        fun row(id: String, name: String, group: String) = JSONObject().put("id",id).put("name",name)
            .put("description",if (group == inputKey) "用于本机语音采集" else "用于本机待办提醒")
            .put("kind","device").put("deviceProvider",group).put("exclusiveGroup",group).put("mark",if (group == inputKey) "麦" else "铃")
            .put("enabled",selected(group) == id).put("local",true).put("tools",JSONArray())
        return buildList {
            RecordingPriority.values().forEach { policy ->
                add(row(policy.id,policy.title,RecordingPriority.GROUP)
                    .put("description",policy.description).put("mark","音"))
            }
            add(row("system-microphone","系统麦克风",inputKey))
            devices.forEach { (id, device) -> add(row(id, device.productName.toString() + " · " + id.takeLast(6),inputKey)) }
            if (mic.startsWith("mic-") && mic !in devices) add(row(mic,"已选麦克风（未连接）",inputKey))
            inputs.forEach { (id, p) -> add(row(id,p.first,inputKey)) }
            add(row("system-reminder","系统提醒",reminderKey))
            reminders.forEach { (id,p) -> add(row(id,p.first,reminderKey)) }
        }
    }

    @Synchronized fun select(id: String, enable: Boolean) {
        val row = rows().single { it.getString("id") == id }
        val group = row.getString("exclusiveGroup")
        if (!enable && selected(group) != id) return
        val value = if (enable) id else "system-$group"
        val temporary = group == inputKey && ConnectedMicrophones.isTemporary(value)
        val saved = if (temporary) "system-microphone" else value
        check(preferences.edit().putString(group,saved).commit())
        if (group == RecordingPriority.GROUP) return
        if (group == inputKey) connectedSelection = value.takeIf { temporary }
        if (packages.active(group) != null) packages.clearGroup(group)
        packages.preferences?.select(group,if (value.startsWith("mic-")) "system-microphone" else value)
    }

    internal fun priority() = RecordingPriority.values().firstOrNull {
        it.id == preferences.getString(RecordingPriority.GROUP,null)
    } ?: RecordingPriority.MUSIC
    internal fun phoneOnly() = priority().phoneOnly(audio?.isMusicActive == true)
    fun binding(group: String) = selected(group) to packages.active(group)?.epoch
    fun newMicrophone(owner: AudioSessionPolicy.Owner = AudioSessionPolicy.Owner.TURN): PcmInput = SelectedInput(owner)
    private fun input(route: PcmInput.Route, owner: AudioSessionPolicy.Owner): Pair<PcmInput,PcmInput.Route?> {
        if (phoneOnly()) return PcmCapture(context,allowShared=false,owner=owner,sessions=audioSessions) to PcmInput.Route.BUILT_IN
        val extension = packages.active(inputKey)
        if (extension != null) return PcmCapture(context,allowShared=false,owner=owner,sessions=audioSessions) to PcmInput.Route.valueOf(extension.provider.getString("route"))
        val id = selected(inputKey)
        if (id == "system-microphone") {
            val external = if (route == PcmInput.Route.BUILT_IN) {
                microphones.pressToTalkDevice(route, physical(), ::describe)
            } else null
            return (external?.let { physicalCapture(it, owner) } ?: PcmCapture(context, owner=owner, sessions=audioSessions)) to null
        }
        inputs[id]?.let { return it.second() to null }
        return physicalCapture(id, owner) to null
    }

    private fun physicalCapture(id: String, owner: AudioSessionPolicy.Owner) =
        PcmCapture(context, allowShared = false, selectedDevice = { physical()[id] }, owner = owner, sessions = audioSessions)
    private fun physicalCapture(device: AudioDeviceInfo, owner: AudioSessionPolicy.Owner) =
        PcmCapture(context, allowShared = false, selectedDevice = { device }, owner = owner, sessions = audioSessions)
    fun refreshCaptures() {
        val obsolete = synchronized(this) {
            val pending = sessions.mapNotNull { it.obsoleteBinding() }
            if (pending.isNotEmpty()) switchingInputs++
            pending
        }
        if (obsolete.isEmpty()) return
        try {
            val failures = obsolete.mapNotNull { runCatching(it).exceptionOrNull() }
            failures.firstOrNull()?.let { throw it }
        } finally { synchronized(this) { switchingInputs-- } }
    }

    private inner class SelectedInput(private val owner: AudioSessionPolicy.Owner) : PcmInput {
        @Volatile private var current: PcmInput? = null
        @Volatile private var lastResource: PcmInput? = null
        private var failed: ((String) -> Unit)? = null
        private var source: Pair<String,String?>? = null
        private var closing = false
        fun boundTo(stamp: Pair<String,String?>) = source == stamp
        fun obsoleteBinding(force: Boolean = false): (() -> Unit)? {
            val previous = current ?: return null
            if (!force && source == binding(inputKey)) return null
            return { cancelBinding(previous,notify=true) }
        }
        override fun access(route: PcmInput.Route) = synchronized(this@AndroidDeviceProviders) {
            val (device,preferred) = input(route, owner)
            device.access(preferred ?: route)
        }
        override fun isRunning() = current?.isRunning() == true
        override fun resourceReleased(): Boolean? = (current ?: lastResource)?.resourceReleased() ?: true
        override fun onResourceReleased(observer: () -> Unit): AutoCloseable = (current ?: lastResource)?.onResourceReleased(observer)
            ?: AutoCloseable {}.also { observer() }
        override fun start(route: PcmInput.Route,onFrame: (ShortArray)->Unit,onFailure: (String)->Unit) =
            synchronized(this@AndroidDeviceProviders) {
                val stamp = binding(inputKey)
                if (isRunning() || closing || switchingInputs > 0 || sessions.any { !it.boundTo(stamp) }) return@synchronized false
                val (device,preferred) = input(route, owner)
                current = device
                lastResource = device
                source = stamp
                failed = onFailure
                val effective = preferred ?: route
                val generation=stamp.second ?: java.util.UUID.randomUUID().toString()
                val trace=com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current?.span("plugin-device-"+java.util.UUID.randomUUID(),
                    "plugin.microphone",org.json.JSONObject().put("pluginId",stamp.first).put("generation",generation))
                fun detail()=org.json.JSONObject().put("identity",stamp.first).put("generation",generation).put("scope","microphone_resource_owner")
                trace?.event("trace.started",org.json.JSONObject().put("profile","plugin").put("profileVersion",2)
                    .put("conditions",org.json.JSONObject().put("uiSubscribed",false).put("remoteExpected",false)))
                trace?.event("plugin.requested",detail().put("route",effective.name))
                val terminal=java.util.concurrent.atomic.AtomicBoolean(false)
                val first=java.util.concurrent.atomic.AtomicBoolean(true)
                if (device.access(effective) != com.mindtravel.reduction.runtime.api.audio.MicrophoneAccess.AVAILABLE) {
                    current = null
                    trace?.event("plugin.failed",detail().put("reason","microphone_access_unavailable"),"failed")
                    return@synchronized false
                }
                val started = device.start(effective, {
                    if(first.getAndSet(false)) trace?.event("plugin.ready",detail().put("observation","first_pcm_frame"))
                    if (current === device) onFrame(it)
                }, {
                    trace?.event("plugin.runtime.error",detail().put("reason",it).put("resourceReleased",device.resourceReleased()==true),"failed")
                    if (current === device) {
                        synchronized(this@AndroidDeviceProviders) { if (current === device) sessions.remove(this) }
                        onFailure(it)
                    }
                })
                if(started) device.onResourceReleased {
                    if(!terminal.getAndSet(true)) trace?.event("plugin.released",detail().put("observation","actual_pcm_owner_release"),"ok")
                } else if(!terminal.getAndSet(true)) trace?.event("plugin.failed",detail().put("reason","microphone_start_rejected"),"failed")
                if (started) sessions.add(this) else current = null
                started
            }
        override fun requestStop() { current?.requestStop() }
        override fun stop() { val device=current; device?.stop(); synchronized(this@AndroidDeviceProviders) { if (device === current) sessions.remove(this) } }
        override fun cancel() { current?.let { cancelBinding(it,notify=false) } }
        private fun cancelBinding(device: PcmInput, notify: Boolean) {
            val listener = synchronized(this@AndroidDeviceProviders) {
                if (current !== device) return
                current = null
                closing = true
                sessions.remove(this)
                failed.takeIf { notify && device.isRunning() }
            }
            try {
                device.cancel()
                listener?.invoke("麦克风提供方已切换")
            } finally { synchronized(this@AndroidDeviceProviders) { closing = false } }
        }
    }

    private var reminderStamp: Pair<String,String?>? = null
    private var reminderAdapter: MemoReminders? = null

    @Synchronized private fun reminder(): MemoReminders {
        val stamp = binding(reminderKey)
        if (reminderStamp == stamp) return checkNotNull(reminderAdapter)
        val extension = packages.active(reminderKey)
        val next = when {
            extension != null -> MemoAlarms(context,extension.provider.getInt("hour"),extension.provider.getInt("minute"),extension.epoch)
            stamp.first == "system-reminder" -> MemoAlarms(context)
            else -> reminders[stamp.first]?.second?.invoke() ?: unavailableReminders
        }
        reminderAdapter?.cancel()
        reminderStamp = stamp
        reminderAdapter = next
        return next
    }

    fun acceptsSystemAlarm(epoch: String?): Boolean {
        val extension = packages.active(reminderKey)
        return if (extension == null) selected(reminderKey) == "system-reminder" && epoch == null else extension.epoch == epoch
    }

    fun afterExchange(store: MemoStore) {
        try {
            refreshCaptures()
            // One exchange may change either the provider or the memos that determine its next alarm.
            alarms.reschedule(store)
        } catch (error: Exception) {
            val close = synchronized(this) {
                runCatching { reminderAdapter?.cancel() }
                reminderAdapter = null
                reminderStamp = null
                sessions.mapNotNull { it.obsoleteBinding(force=true) }
            }
            close.forEach { runCatching(it) }
            com.mindtravel.reduction.logging.diagnostics.Logs.add("无法复核同步后的设备提供方：" + error.javaClass.simpleName)
        }
    }
    private val unavailableReminders = object : MemoReminders {
        override fun capabilities(): MemoReminders.Capabilities? = null
        override fun reschedule(store: MemoStore) { MemoAlarms(context).cancel() }
        override fun show(memos: List<MemoStore.Memo>, store: MemoStore) = false
    }
    val alarms: MemoReminders = object : MemoReminders {
        override fun capabilities() = reminder().capabilities()
        override fun reschedule(store: MemoStore) = synchronized(this@AndroidDeviceProviders) { reminder().reschedule(store) }
        override fun show(memos: List<MemoStore.Memo>,store: MemoStore) = synchronized(this@AndroidDeviceProviders) {
            val adapter = reminder()
            adapter.capabilities()?.notify == true && adapter.show(memos,store)
        }
        override fun cancel() = synchronized(this@AndroidDeviceProviders) { reminder().cancel() }
    }
}
