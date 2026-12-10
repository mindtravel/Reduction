package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.platform.android.sync.PhoneWorkspaceControl
import com.mindtravel.reduction.runtime.api.materials.BlobHash

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.conversation.acceptWorkspaceNotification
import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.workflow.ConversationDeliveryProtocol
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The callback reads actual committed HistoryRepository facts after accepting an event. */
class PhoneNotificationReceiptTest {
    @get:Rule val folder=TemporaryFolder()
    private fun trace(name:String,h:Fixture,event:String) {
        val output=System.getProperty("reduction.phoneWorkspaceEvidence")?:return
        val receipt=h.readReceipt(h.event)
        val steps=JSONArray()
        if(receipt!=null)steps.put(JSONObject().put("event",if(receipt.getString("outcome")=="saved")"FN01" else "FN02").put("proof",receipt))
        steps.put(JSONObject().put("event",event).put("proof",JSONObject().put("acks",JSONArray(h.acks))
            .put("persisted",receipt?:JSONObject.NULL).put("accepts",h.accepts)))
        File(output,"$name.json").apply {parentFile.mkdirs();writeText(JSONObject().put("scenario",name).put("steps",steps).toString(2))}
    }
    @Test fun savedAckUsesThePersistedDisplayedTextRatherThanTheInboundSummary() {
        val h=Fixture(folder.newFolder())
        h.control.drain(h.profile)
        val receipt=h.acks.single().getJSONObject("receipt")
        assertEquals("saved",receipt.getString("outcome")); assertEquals("Actual saved display",receipt.getString("displayed"))
        assertNotEquals(h.event.getString("summary"),receipt.getString("displayed"))
        assertTrue(receipt.similar(h.readReceipt(h.event)))
        assertEquals(listOf("notifications","ack-notification"),h.operations)
        trace("saved-ack",h,"FN04")
    }
    @Test fun clearedAckReadsTheCommittedCutoff() {
        val h=Fixture(folder.newFolder()); h.mode="cleared"
        h.control.drain(h.profile)
        val receipt=h.acks.single().getJSONObject("receipt")
        assertEquals("cleared",receipt.getString("outcome")); assertEquals(300L,receipt.getLong("clearedAt"))
        assertTrue(receipt.similar(h.readReceipt(h.event)))
        trace("cleared-ack",h,"FN04")
    }
    @Test fun sealedPhoneDeliveryAcknowledgesTheSummaryStoredByTheRealConversation() {
        val root=folder.newFolder()
        val h=Fixture(root)
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val settings=object:SettingsGateway { override fun load()=AppSettings(autoSpeak=false) }
        val events=object:EventSink { override fun emit(event:NativeEvent)=Unit }
        val cache=TtsCache(File(root,"speech"))
        val audio=object:AudioGateway {
            override fun transcribe(apiKey:String,wav:ByteArray):String=error("No transcription in this receive test")
            override fun synthesize(apiKey:String,text:String,voice:String):ByteArray=error("No playback in this receive test")
        }
        val output=object:SpeechOutput {
            override fun start(onStart:()->Unit,onDone:()->Unit):Long=error("No playback in this receive test")
            override suspend fun send(pcm:ByteArray,token:Long)=false
            override fun finish(token:Long)=Unit
            override fun stop()=Unit
        }
        val speech=SpeechController(settings,ReplyStreamer(TtsSynthesizer(audio,cache),output,scope),cache,events)
        val gateway=object:ChatGateway {
            override fun stream(request:ChatRequest,onEvent:(ChatStreamEvent)->Unit)=error("Mirror and precomputed summary need no model")
        }
        val chat=ChatController(settings,ChatSession(gateway),speech=speech,say={},emitter=events,scope=scope)
        val conversation=Conversation(settings,h.history,CardRepository(h.personal,File(root,"cards")),com.mindtravel.reduction.plugin.skill.PromptPack,chat,events,{"2026-12-01"})
        val announcements=mutableListOf<Pair<String,String>>()
        conversation.onWorkspaceDelivery={id,text->announcements.add(id to text)}
        h.realAcceptance=conversation::acceptWorkspaceNotification
        val expected="已核对原件，结果可读。"
        h.event.put("assistantSummary",expected)
        try {
            h.control.drain(h.profile)
            h.control.drain(h.profile)
            val receipts=h.acks.map { it.getJSONObject("receipt") }
            assertEquals(listOf(expected,expected),receipts.map { it.getString("displayed") })
            assertEquals(expected,h.readReceipt(h.event)!!.getString("displayed"))
            assertEquals(listOf("workspace-result-"+h.event.getString("id") to expected),announcements)
            assertEquals("Inbound raw result",h.event.getString("summary"))
        } finally { speech.dispose();scope.cancel() }
    }
    @Test fun acceptanceWithoutReadbackAndBusyDeliveryNeverAckANewEvent() {
        for(mode in listOf("unrecorded","busy")) {
            val h=Fixture(folder.newFolder()); h.mode=mode
            h.control.drain(h.profile)
            assertTrue(h.acks.isEmpty()); assertNull(h.readReceipt(h.event))
            trace("receipt-$mode",h,"FN03")
        }
    }
    @Test fun wrongLibraryOrConversationIsRejectedBeforeHistoryAccept() {
        for(field in listOf("libraryId","conversationId")) {
            val h=Fixture(folder.newFolder()); h.event.put(field,"foreign")
            assertNotNull(runCatching { h.control.drain(h.profile) }.exceptionOrNull())
            assertEquals(0,h.accepts); assertTrue(h.acks.isEmpty())
        }
    }
    @Test fun changedPeerAfterReceiptReadCannotReceiveTheOldAck() {
        val h=Fixture(folder.newFolder()); h.afterReceipt={h.replacePeer()}
        h.control.drain(h.profile)
        assertTrue(h.acks.isEmpty()); assertEquals(1,h.accepts)
        assertEquals("saved",h.readReceipt(h.event)!!.getString("outcome"))
        trace("changed-ack-peer",h,"FN05")
    }
    @Test fun legacyAcceptanceIsOnlyAnIdAckAndDoesNotManufactureATypedReceipt() {
        val h=Fixture(folder.newFolder()); h.event.remove("protocol"); h.mode="unrecorded"
        h.control.drain(h.profile)
        assertEquals(1,h.acks.size); assertFalse(h.acks.single().has("receipt")); assertNull(h.readReceipt(h.event))
    }

    private class Fixture(root:File):PcGateway {
        val profile=PcProfile("notification.fixture",22,"reduction-sync")
        val personal=PersonalStore(JdbcLedger(File(root,"phone.sqlite")))
        val desktopStore=PersonalStore(JdbcLedger(File(root,"desktop.sqlite")))
        val client=SealedPersonalExchange(personal); val desktop=SealedPersonalExchange(desktopStore)
        private val phone=BlobHash.of(publicKey().toByteArray()).value
        val peer get()=requireNotNull(client.controlPairing(phone)).identity
        val history=HistoryRepository(personal,File(root,"checkpoint.json"),{null})
        private var snapshot=HistoryRepository.Snapshot(emptyList(),0,emptySet())
        private lateinit var writer:HistoryRepository.Writer
        val event=JSONObject()
        val acks=mutableListOf<JSONObject>(); val operations=mutableListOf<String>()
        var mode="saved"; var accepts=0; var afterReceipt:()->Unit={}
        var realAcceptance: ((JSONObject)->Boolean)? = null
        val control=PhoneWorkspaceControl(client,this,{profile},File(root,"questions"),::accept,{},
            notificationReceipt={ message ->
                if(message.optString("protocol")!=ConversationDeliveryProtocol.PROTOCOL)null else readReceipt(message).also{afterReceipt()}
            })
        init {
            pair()
            client.transfer(requireNotNull(client.controlPairing(phone)),{true}) {packet,part->desktop.acceptTransfer(packet,part).payload}
            personal.transaction {put(PersonalMessage(MessageId("origin"),"user","Original request",123))}
            writer=history.load {snapshot=it}
            event.put("protocol",ConversationDeliveryProtocol.PROTOCOL).put("id","a".repeat(64)).put("sourceMessageId","core-message")
                .put("workspaceId","lab").put("workspaceBinding","binding").put("libraryId",personal.libraryId.value).put("conversationId","assistant-main")
                .put("originMessageId","origin").put("originAt",123).put("targetSource","phone/fixture").put("recipientSource","phone/fixture")
                .put("turn","turn").put("summary","Inbound raw result").put("kind","reply")
        }
        private fun pair() {
            val reply=desktop.pairDirect(JSONObject().put("phone",phone).put("library",desktopStore.libraryId.value))
            client.saveDirectPairing(reply,desktopStore.libraryId,phone){true}
        }
        fun replacePeer() {
            desktopStore.transaction {setMeta("seal.phone",null);setMeta("seal.key",null)}
            personal.transaction {setMeta("seal.desktopLibrary",null);setMeta("seal.ownPhone",null);setMeta("seal.desktopKey",null)}
            pair()
        }
        private fun accept(message:JSONObject):Boolean {
            accepts++
            realAcceptance?.let { return it(message) }
            if(mode=="busy")return false
            if(mode=="unrecorded")return true
            if(mode=="cleared") {
                assertEquals(HistoryRepository.SaveResult.SAVED,writer.save(HistoryRepository.Snapshot(emptyList(),300,emptySet()),true))
                return history.recordClearedNotification(message.getString("id"),message.getString("originMessageId"),message.getLong("originAt"),
                    message.getString("targetSource"),message.getString("recipientSource"),message.getString("libraryId")) {emptyList()}
            }
            val line="workspace-result-"+message.getString("id")
            val identity=HistoryRepository.DeliveryIdentity(message.getString("id"),message.getString("originMessageId"),message.getLong("originAt"),
                message.getString("targetSource"),message.getString("recipientSource"),message.getString("libraryId"))
            val next=HistoryRepository.Snapshot(snapshot.entries+HistoryRepository.Entry(line,"assistant","Actual saved display",124),snapshot.clearedAt,
                snapshot.workspaceDeliveryReceipts+line,identity)
            val saved=writer.save(next,false)==HistoryRepository.SaveResult.SAVED
            if(saved)snapshot=next
            return saved
        }
        fun readReceipt(message:JSONObject)=history.workspaceDeliveryReceipt(message.getString("id"),message.getString("originMessageId"),message.getLong("originAt"),
            message.getString("targetSource"),message.getString("recipientSource"),message.getString("libraryId"))
        override fun sendToPinnedHost(profile:PcProfile,hostKey:String,command:String,input:ByteArray,cancellation:CancelSignal?):String {
            assertEquals(this.profile,profile);assertEquals("notification-pin",hostKey);assertEquals(PhoneWorkspaceControl.COMMAND,command)
            return desktop.acceptControl(JSONObject(input.toString(Charsets.UTF_8))) {identity,packet->
                assertEquals(peer,identity); val operation=packet.getString("operation");operations+=operation
                JSONObject().put("protocol","workspace-control-v1").put("value",when(operation) {
                    "notifications"->JSONArray().put(event)
                    "ack-notification"->{acks+=JSONObject(packet.toString());true}
                    else->error("Unexpected operation "+operation)
                })
            }.toString()
        }
        override fun publicKey()="notification-phone"
        override fun pairedHostKey(profile:PcProfile)="notification-pin"
        override fun isConnected()=true
        override fun connect(profile:PcProfile)=error("Unexpected connection")
        override fun close()=Unit
        override fun info(profile:PcProfile):PcInfo=error("Unexpected info")
        override fun exec(profile:PcProfile,command:String)=error("Unpinned exec")
        override fun send(profile:PcProfile,command:String,input:ByteArray)=error("Unpinned send")
        override fun watchUpdates(profile:PcProfile,manifestUrl:String,onLine:(String)->Unit):AutoCloseable=error("Unexpected watch")
    }
}
