package com.mindtravel.reduction.platform.android

import android.content.Context
import android.content.ContextWrapper
import com.mindtravel.reduction.runtime.api.audio.MicrophoneAccess
import com.mindtravel.reduction.runtime.api.audio.PcmInput
import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.plugin.standard.tasks.MemoReminders
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore
import com.mindtravel.reduction.platform.android.audio.AndroidDeviceProviders
import java.nio.file.Files

/** Use private test preferences and a simulated input so this contract never requests the device microphone. */
internal fun verifyDeviceProviders(context: Context) {
    val directory = Files.createTempDirectory(context.cacheDir.toPath(),"capability-devices").toFile()
    val prefs = directory.name
    val scoped = object : ContextWrapper(context) {
        override fun getSharedPreferences(name: String,mode: Int) = context.getSharedPreferences(prefs,mode)
    }
    try {
        val packages = CapabilityPackages(directory)
        val store = com.mindtravel.reduction.data.storage.library.PersonalStore(com.mindtravel.reduction.platform.android.app.AndroidLedger(java.io.File(directory,"library.sqlite3")))
        val library = com.mindtravel.reduction.plugin.standard.settings.LibrarySettings(store)
        val memos = MemoStore(store)
        val remote = com.mindtravel.reduction.data.storage.library.PersonalStore(com.mindtravel.reduction.platform.android.app.AndroidLedger(java.io.File(directory,"desktop.sqlite3")))
        val peer = com.mindtravel.reduction.data.sync.SealedPersonalExchange(remote)
        val client = com.mindtravel.reduction.data.sync.SealedPersonalExchange(store)
        val identity = com.mindtravel.reduction.runtime.api.materials.BlobHash.of("test phone".toByteArray()).value
        val reply = peer.pairDirect(org.json.JSONObject().put("library",remote.libraryId.value).put("phone",identity))
        val pair = client.saveDirectPairing(reply,remote.libraryId,identity) { true }
        fun receive() = client.transfer(pair,{true}) { packet, part -> peer.acceptTransfer(packet,part).payload }
        val remoteSettings = com.mindtravel.reduction.plugin.standard.settings.LibrarySettings(remote)
        packages.bindLibrary(library)
        val devices = AndroidDeviceProviders(scoped,packages)
        var remindersCancelled = 0
        var remindersScheduled = 0
        val reminder = object : MemoReminders {
            override fun capabilities() = MemoReminders.Capabilities(false,true)
            override fun reschedule(store: MemoStore) { remindersScheduled++ }
            override fun show(memos: List<MemoStore.Memo>,store: MemoStore) = true
            override fun cancel() { remindersCancelled++ }
        }
        devices.registerReminder("host-first-alarm","First reminder", { reminder })
        devices.registerReminder("host-notify","Next reminder", { reminder })
        devices.select("host-first-alarm",true)
        var starts = 0
        var cancels = 0
        var failures = 0
        var whileClosing: () -> Unit = {}
        fun microphone() = object : PcmInput {
            private var running = false
            override fun access(route: PcmInput.Route) = MicrophoneAccess.AVAILABLE
            override fun isRunning() = running
            override fun start(route: PcmInput.Route,onFrame:(ShortArray)->Unit,onFailure:(String)->Unit):Boolean {
                running = true; starts++; onFrame(shortArrayOf(42)); return true
            }
            override fun requestStop() { running = false }
            override fun stop() { running = false }
            override fun cancel() { whileClosing(); cancels++; running = false }
        }
        devices.registerMicrophone("host-first","First",::microphone)
        devices.registerMicrophone("host-second","Second",::microphone)
        val input = devices.newMicrophone()
        devices.select("host-first",true)
        receive()
        check(remoteSettings.selection("microphone") == "host-first")
        devices.alarms.reschedule(memos)
        check(input.start(PcmInput.Route.DEFAULT,{ check(it.single() == 42.toShort()) },{ failures++ }))
        remoteSettings.select("microphone","host-second")
        remoteSettings.select("reminder","host-notify")
        check(receive().changed)
        whileClosing = { check(!devices.newMicrophone().start(PcmInput.Route.DEFAULT,{},{})) }
        devices.afterExchange(memos)
        whileClosing = {}
        check(remindersCancelled == 1 && remindersScheduled == 2)
        check(cancels == 1 && failures == 1 && !input.isRunning())
        check(input.start(PcmInput.Route.DEFAULT,{},{ failures++ }))
        devices.refreshCaptures()
        check(starts == 2 && cancels == 1 && input.isRunning())
        remoteSettings.select("public-card","block-private")
        check(receive().changed)
        devices.afterExchange(memos)
        check(remindersScheduled == 3 && remindersCancelled == 1 && cancels == 1 && input.isRunning())
        input.stop()
        check(devices.alarms.capabilities() == reminder.capabilities())
        val reopened = AndroidDeviceProviders(scoped,CapabilityPackages(directory).also { it.bindLibrary(library) })
        reopened.registerMicrophone("host-second","Second",::microphone)
        reopened.registerReminder("host-notify","Test", { reminder })
        val enabled = reopened.rows().filter { it.getBoolean("enabled") }.map { it.getString("id") }.toSet()
        check(enabled == setOf("host-second","host-notify"))
        val privacy = com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy.builtIn(
            { path -> scoped.assets.open(path).bufferedReader().use { it.readText() } }, { packages.selected("public-card",null) }, packages)
        check(runCatching { privacy.project("<card-private>secret</card-private>") }.isFailure)
        check(privacy.project("public") == "public")
        check(input.start(PcmInput.Route.DEFAULT,{},{ failures++ }))
        remoteSettings.select("microphone","ext-unavailable")
        remoteSettings.select("reminder","ext-unavailable-reminder")
        remoteSettings.select("public-card","ext-unavailable-privacy")
        check(receive().changed)
        devices.afterExchange(memos)
        check(!input.isRunning() && failures == 2 && cancels == 2)
        check(!input.start(PcmInput.Route.DEFAULT,{},{}))
        check(remindersCancelled == 2 && devices.alarms.capabilities() == null)
        check(runCatching { privacy.project("ordinary text") }.isFailure)
        remoteSettings.select("microphone","mic-foreign-physical-id")
        check(receive().changed)
        check(reopened.rows().none { it.getString("id") == "mic-foreign-physical-id" })
    } finally {
        context.deleteSharedPreferences(prefs)
        directory.deleteRecursively()
    }
}
