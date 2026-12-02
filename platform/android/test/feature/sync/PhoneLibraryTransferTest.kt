package com.mindtravel.reduction.platform.android.feature.sync

import com.mindtravel.reduction.platform.android.sync.PhoneSync
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PhoneLibraryTransferTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun pinnedPhoneSyncDownloadsInPartsAndRejectsAChangedHostBeforeCommit() {
        val phone = PersonalStore(JdbcLedger(File(tmp.root,"phone.db")))
        val desktop = PersonalStore(JdbcLedger(File(tmp.root,"desktop.db")))
        val server = SealedPersonalExchange(desktop)
        val id = CardId("server-card")
        desktop.transaction { put(Card(id,"large original")) }
        val bytes = ByteArray(15*1024*1024) { 0xff.toByte() }
        val refs = (0 until 6).map { n ->
            bytes[0] = n.toByte()
            desktop.attach(id,"original-$n.bin","application/octet-stream",bytes.inputStream())
        }
        val profile = PcProfile("fixture",22,"fixture-user")
        val settings = object : SettingsGateway {
            override fun load() = AppSettings(pcHost=profile.host,pcUser=profile.user,pcPort=profile.port)
        }
        var pin = "test-host"
        var cut = true
        var revision = 0L
        var supersede = false
        lateinit var sync: PhoneSync
        val routes = mutableListOf<String>()
        val states = mutableListOf<Pair<String, Boolean>>()
        val progresses = mutableListOf<Triple<Int, Int, Boolean>>()
        val gateway = object : PcGateway {
            override fun publicKey() = "temporary phone key"
            override fun isConnected() = true
            override fun pairedHostKey(profile: PcProfile) = pin
            override fun connect(profile: PcProfile) = Unit
            override fun close() = Unit
            override fun info(profile: PcProfile) = error("unused")
            override fun exec(profile: PcProfile,command: String) = error("unpinned command")
            override fun send(profile: PcProfile,command: String,input: ByteArray) = error("unpinned send")
            override fun watchUpdates(profile: PcProfile,manifestUrl: String,onLine: (String)->Unit) = error("unused")
            override fun sendToPinnedHost(profile: PcProfile,hostKey: String,command: String,input: ByteArray,cancellation: CancelSignal?): String {
                assertEquals("test-host",hostKey)
                val route = command.substringAfterLast('/')
                routes.add(route)
                if (route=="health") {
                    assertEquals(0,input.size)
                    return server.health().toString()
                }
                val body = JSONObject(input.toString(Charsets.UTF_8))
                return when (route) {
                    "pair" -> server.pairDirect(body)
                    "parts","exchange" -> server.acceptTransfer(body,route=="parts").payload.also {
                        if (route=="parts" && cut) pin="other-host"
                        if (route=="parts" && supersede) {
                            // The profile can be edited and restored without changing the final host fields.
                            revision += 2
                            sync.pcProfileChanged()
                        }
                    }
                    else -> error("unexpected pinned route")
                }.toString()
            }
        }
        var notifications = 0
        sync = PhoneSync(SealedPersonalExchange(phone),gateway,settings,CoroutineScope(Dispatchers.Unconfined),
            onApplied={ notifications++ }, profileRevision={ revision },
            onLibraryStateChanged={ states += sync.libraryState() to (phone.card(id) != null) },
            onLibraryProgressChanged={
                val update = JSONObject(sync.libraryStatusJson())
                if (update.has("totalOriginals")) progresses += Triple(update.getInt("verifiedOriginals"),
                    update.getInt("totalOriginals"), phone.card(id) != null)
            })
        assertEquals("waiting",sync.libraryState())
        assertThrows(IllegalArgumentException::class.java) { sync.exchangeWith(profile) }
        assertNull(phone.card(id))
        assertEquals(0,notifications)
        assertEquals(listOf("syncing" to false,"retry" to false),states)
        assertEquals(listOf(Triple(0,6,false)),progresses)
        assertFalse(JSONObject(sync.libraryStatusJson()).has("totalOriginals"))
        pin="test-host"
        cut=false
        supersede=true
        assertThrows(IllegalArgumentException::class.java) { sync.exchangeWith(profile) }
        assertEquals("waiting",sync.libraryState())
        assertNull(phone.card(id))
        assertEquals(0,notifications)
        assertFalse(JSONObject(sync.libraryStatusJson()).has("totalOriginals"))
        supersede=false
        routes.clear()
        progresses.clear()
        states.clear()
        assertFalse(sync.exchangeWith(profile))
        assertEquals(1,notifications)
        assertEquals(listOf("syncing" to false, "synced" to true), states)
        assertEquals((0..6).map { Triple(it,6,false) }, progresses)
        assertFalse(JSONObject(sync.libraryStatusJson()).has("totalOriginals"))
        assertEquals(listOf("health","exchange","exchange") + List(120) { "parts" },routes)
        assertEquals(refs,phone.listAttachments(id))
        refs.forEachIndexed { n,ref ->
            bytes[0] = n.toByte()
            assertArrayEquals(bytes,phone.openOriginal(ref.id).use { it.readBytes() })
        }
    }

    @Test fun relayNeedsInvitationAndAnEmptyLibraryCanStillConfirmSync() {
        val phone = PersonalStore(JdbcLedger(File(tmp.root,"empty-phone.db")))
        val desktop = PersonalStore(JdbcLedger(File(tmp.root,"empty-desktop.db")))
        val server = SealedPersonalExchange(desktop)
        val profile = PcProfile("fixture",22,"reduction-sync")
        val settings = object : SettingsGateway {
            override fun load() = AppSettings(pcHost=profile.host,pcUser=profile.user,pcPort=profile.port)
        }
        val requested = mutableListOf<String>()
        val gateway = object : PcGateway {
            override fun publicKey() = "fixture relay phone key"
            override fun isConnected() = true
            override fun pairedHostKey(profile: PcProfile) = "pinned"
            override fun connect(profile: PcProfile) = Unit
            override fun close() = Unit
            override fun info(profile: PcProfile) = error("unused")
            override fun exec(profile: PcProfile,command: String) = error("unpinned command")
            override fun send(profile: PcProfile,command: String,input: ByteArray) = error("unpinned send")
            override fun watchUpdates(profile: PcProfile,manifestUrl: String,onLine: (String)->Unit) = error("unused")
            override fun sendToPinnedHost(profile: PcProfile,hostKey: String,command: String,input: ByteArray,cancellation: CancelSignal?): String {
                assertEquals("pinned",hostKey)
                val route = command.substringAfterLast('/')
                requested += route
                if (route == "health") return server.health().toString()
                val data = JSONObject(input.toString(Charsets.UTF_8))
                return when (route) {
                    "join" -> server.acceptInvitation(data) {}
                    "exchange", "parts" -> server.acceptTransfer(data,route == "parts").payload
                    else -> error(route)
                }.toString()
            }
        }
        val sync = PhoneSync(SealedPersonalExchange(phone),gateway,settings,CoroutineScope(Dispatchers.Unconfined))
        assertFalse(sync.exchangeWith(profile))
        assertEquals("pairing-required",sync.libraryState())
        assertEquals(listOf("health"),requested)
        sync.joinWithCode(server.issueInvitation())
        assertEquals("syncing",sync.libraryState())
        assertNotEquals(desktop.libraryId,phone.libraryId)
        assertTrue(phone.cards().isEmpty())
        assertFalse(sync.exchangeWith(profile))
        assertEquals(desktop.libraryId,phone.libraryId)
        assertTrue(phone.cards().isEmpty())
        assertEquals("synced",sync.libraryState())
        assertEquals(listOf("health","health","join","health","exchange","exchange"),requested)

        requested.clear()
        val cardId = CardId("incremental-card")
        val original = "new original".toByteArray()
        desktop.transaction { put(Card(cardId,"Incremental card")) }
        val reference = desktop.attach(cardId,"original.txt","text/plain",original.inputStream())
        assertFalse(sync.exchangeWith(profile))
        assertEquals("Incremental card",phone.card(cardId)?.title)
        assertArrayEquals(original,phone.openOriginal(reference.id).use { it.readBytes() })
        assertEquals("synced",sync.libraryState())
        assertEquals(listOf("health","exchange","exchange","parts"),requested)
    }
}
