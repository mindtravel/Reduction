package com.mindtravel.reduction.checks.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.standard.chat.conversation.AssistantTurnCapabilities
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.conversation.acceptWorkspaceNotification

import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine


import com.mindtravel.reduction.app.desktopsuperagent.superagent.ConversationDeliveryAccess
import com.mindtravel.reduction.app.desktopsuperagent.superagent.ConversationDeliveryDesktop
import com.mindtravel.reduction.app.desktopsuperagent.superagent.ConversationDeliveryHost
import com.mindtravel.reduction.app.desktopsuperagent.superagent.ConversationDeliveryReceipt
import com.mindtravel.reduction.app.desktopsuperagent.superagent.ConversationDeliveryRoute
import com.mindtravel.reduction.app.desktopsuperagent.superagent.ConversationDeliveryScope
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentConversationDelivery

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.runtime.api.storage.SqliteDatabase
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Effects
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Outbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SendResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthBoard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.*
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class SuperAgentConversationDeliveryTest {
    @get:Rule val folder=TemporaryFolder()
    private fun fixture(name:String="delivery")=DeliveryFixture(File(folder.root,name))

    /** Stored delivery ids digest the protocol name, so these exact bytes must never move. */
    @Test fun deliveryIdentifierBytesStayStable():Unit=fixture().use { h->
        val fixed=SuperAgentConversationDelivery(ConversationDeliveryScope("workspace-1","binding-1","library-1"),
            JdbcSqliteDatabase(File(h.root,"stable-delivery.sqlite")),h,{0})
        try {
            assertEquals("048cc3da029dfa4e950e9a35b08608ca36321ff6c07eac563275a910f5c26dfb",fixed.deliveryId("core-1"))
        } finally { fixed.close() }
    }

    @Test fun originalThreadReadsThePersistedAnswerRouteTopic():Unit=fixture().use { h->
        h.phone.store.transaction{put(PersonalMessage(MessageId("answer-message"),"user","Saved answer",1000))}
        val reference=AssistantMessageRef(h.library.value,"assistant-main","answer-message")
        val answered="assistant-thread-asking-work"
        h.bridge.registerOriginal(ConversationDeliveryRoute(reference,1000,DeliveryFixture.PHONE,"answer-turn",answered))
        assertEquals(answered,h.bridge.originalThread(reference))
        assertNull(h.bridge.originalThread(AssistantMessageRef(h.library.value,"assistant-main","unregistered")))
    }
    /** A message submitted before the upgrade may be submitted again afterwards without being refused. */
    @Test fun aRouteSavedBeforeTopicsAcceptsTheSameMessageAgainAndKeepsItsTopic():Unit=fixture().use { h->
        h.phone.store.transaction{put(PersonalMessage(MessageId("before-upgrade"),"user","Saved before the upgrade",1000))}
        h.phone.store.transaction{put(PersonalMessage(MessageId("after-upgrade"),"user","Saved after the upgrade",1000))}
        val reference=AssistantMessageRef(h.library.value,"assistant-main","before-upgrade")
        val legacy=AssistantIngress.legacyThread(reference).id
        val first=ConversationDeliveryRoute(reference,1000,DeliveryFixture.PHONE,"first-turn",legacy)
        val id=h.bridge.registerOriginal(first)
        h.withoutThreadField(id)
        assertEquals(legacy,h.bridge.originalThread(reference))

        assertEquals(id,h.bridge.registerOriginal(ConversationDeliveryRoute(reference,1000,DeliveryFixture.PHONE,"retry-turn")))
        assertEquals(legacy,h.bridge.originalThread(reference))
        assertThrows(IllegalArgumentException::class.java){
            h.bridge.registerOriginal(ConversationDeliveryRoute(reference,1000,DeliveryFixture.PHONE,"other","assistant:another-topic"))
        }
        assertThrows(IllegalArgumentException::class.java){
            h.bridge.registerOriginal(ConversationDeliveryRoute(reference,2000,DeliveryFixture.PHONE,"retry-turn"))
        }
        // A route that does carry a topic still refuses any other one.
        val current=AssistantMessageRef(h.library.value,"assistant-main","after-upgrade")
        h.bridge.registerOriginal(ConversationDeliveryRoute(current,1000,DeliveryFixture.PHONE,"turn"))
        assertThrows(IllegalArgumentException::class.java){
            h.bridge.registerOriginal(ConversationDeliveryRoute(current,1000,DeliveryFixture.PHONE,"turn",AssistantIngress.legacyThread(current).id))
        }
    }

    @Test fun queueAndLegacyAckDoNotClaimConversationPersistence():Unit=fixture().use { h->
        val message=h.original(DeliveryFixture.PHONE);val work=h.stage(message);val id=h.bridge.deliveryId(message.id)
        assertTrue(id.matches(Regex("[a-f0-9]{64}")));assertFalse(work.toCompletableFuture().isDone)
        h.proof("source-pending",JSONObject().put("futureDone",work.toCompletableFuture().isDone).put("facts",h.bridge.facts(DeliveryFixture.PHONE,id))
            .put("core",h.core.receipts.get(message.id)!!.toJson()))
        assertFalse(h.bridge.acknowledge(DeliveryFixture.PHONE,id,JSONObject().put("outcome","saved").put("displayed","forged before offer")))
        val event=h.bridge.pending(DeliveryFixture.PHONE).getJSONObject(0)
        assertEquals(SuperAgentConversationDelivery.PROTOCOL,event.getString("protocol"))
        assertEquals(h.library.value,event.getString("libraryId"));assertEquals(h.route.reference.messageId,event.getString("originMessageId"))
        assertTrue(h.bridge.acknowledge(DeliveryFixture.PHONE,id,null))
        assertFalse(work.toCompletableFuture().isDone);assertEquals("pending",h.core.receipts.get(message.id)!!.status)
        assertFalse(h.bridge.facts(DeliveryFixture.PHONE,id)!!.getBoolean("historySaved"))
        assertTrue(h.phone.results().isEmpty());assertTrue(h.desktop.results().isEmpty())
        h.proof("queued",JSONObject().put("id",id).put("futureDone",work.toCompletableFuture().isDone)
            .put("facts",h.bridge.facts(DeliveryFixture.PHONE,id)).put("core",h.core.receipts.get(message.id)!!.toJson()))
    }
    @Test fun desktopCommitAndExplicitPhoneMirrorUseActualHistoryAndAnnounceOnce():Unit=fixture().use { h->
        val message=h.original(SuperAgentConversationDelivery.DESKTOP,text="已完成核对。\n\n[证据](#card=evidence)")
        h.publish(message);h.awaitQueued(message)
        assertEquals("pending",h.core.receipts.get(message.id)!!.status);assertEquals(0,h.bridge.pending(DeliveryFixture.PHONE).length())
        assertEquals(1,h.bridge.deliverDesktop());assertEquals("sent",h.core.receipts.get(message.id)!!.status)
        val id=h.bridge.deliveryId(message.id)
        assertEquals(1,h.desktop.announcements.size);assertTrue(h.desktop.results().single().getString("id").endsWith(id))
        // The actual PersonalSnapshot transfers originals, not device-local result metadata.
        h.phone.store.transaction{replace(h.desktop.store.snapshot())};h.phone.conversation.reloadPersonalMessages()
        assertTrue(h.phone.results().isEmpty())
        val event=h.bridge.pending(DeliveryFixture.PHONE).getJSONObject(0)
        assertTrue(event.getBoolean("mirrored"));assertEquals(h.desktop.results().single().getString("content"),event.getString("displayed"))
        assertTrue(h.phone.conversation.acceptWorkspaceNotification(event))
        val receipt=requireNotNull(h.phone.receipt(event))
        assertTrue(h.bridge.acknowledge(DeliveryFixture.PHONE,id,receipt))
        assertEquals(h.desktop.results().single().getString("content"),h.phone.results().single().getString("content"))
        assertTrue(h.phone.announcements.isEmpty());assertEquals(0,h.bridge.pending(DeliveryFixture.PHONE).length())
        h.proof("desktop-mirror",JSONObject().put("desktop",h.desktop.rows()).put("phone",h.phone.rows())
            .put("desktopAnnouncements",h.desktop.announcements.size).put("phoneAnnouncements",h.phone.announcements.size)
            .put("facts",h.bridge.facts(DeliveryFixture.PHONE,id)))
    }
    /** The desktop saving a reply settles it, so an absent phone cannot hold the workspace's reply open; the phone still collects and announces its own copy. */
    @Test fun aReplyToAPhoneRequestSettlesWhenTheDesktopSavesItAndThePhoneCollectsItLater():Unit=fixture().use { h->
        val message=h.original(DeliveryFixture.PHONE);val work=h.stage(message)
        h.proof("phone-pending",JSONObject().put("futureDone",work.toCompletableFuture().isDone).put("facts",h.bridge.facts(DeliveryFixture.PHONE,h.bridge.deliveryId(message.id))))
        h.bridge.pending(SuperAgentConversationDelivery.DESKTOP)
        h.proof("phone-offered",JSONObject().put("futureDone",work.toCompletableFuture().isDone).put("facts",h.bridge.facts(SuperAgentConversationDelivery.DESKTOP,h.bridge.deliveryId(message.id))))
        assertEquals(1,h.bridge.deliverDesktop());assertTrue(h.desktop.announcements.isEmpty())
        assertEquals(SendResult.sent,work.toCompletableFuture().get(5,TimeUnit.SECONDS));assertEquals("sent",h.core.receipts.get(message.id)!!.status)
        assertTrue(h.phone.results().isEmpty())
        h.proof("phone-mirrored",JSONObject().put("futureDone",work.toCompletableFuture().isDone).put("facts",h.bridge.facts(SuperAgentConversationDelivery.DESKTOP,h.bridge.deliveryId(message.id)))
            .put("announcements",h.desktop.announcements.size).put("history",h.desktop.rows()))
        val event=h.bridge.pending(DeliveryFixture.PHONE).getJSONObject(0)
        assertFalse(event.optBoolean("mirrored"));assertTrue(h.phone.conversation.acceptWorkspaceNotification(event))
        assertTrue(h.bridge.acknowledge(DeliveryFixture.PHONE,event.getString("id"),h.phone.receipt(event)))
        assertEquals(1,h.phone.results().size);assertEquals(0,h.bridge.pending(DeliveryFixture.PHONE).length())
        assertEquals(1,h.phone.announcements.size);assertTrue(h.desktop.announcements.isEmpty())
        assertEquals("sent",h.core.receipts.get(message.id)!!.status)
        h.proof("phone-confirmed",JSONObject().put("futureDone",work.toCompletableFuture().isDone).put("facts",h.bridge.facts(DeliveryFixture.PHONE,event.getString("id")))
            .put("core",h.core.receipts.get(message.id)!!.toJson()).put("applied",h.applied(event.getString("id"))))
    }
    @Test fun fullReportIsCheckedAtCommitAndReplayOnlySavesItOnce():Unit=fixture().use { h ->
        val original = "测试来源与核查结果。".repeat(500)
        val message = h.original(SuperAgentConversationDelivery.DESKTOP, text="查看已保存的工单报告").copy(ticketId="current")
        val ref = JSONObject().put("harnessId","superagent").put("workspaceId",h.scope.workspaceId).put("workspaceIdentity",h.scope.bindingId).put("resource","ticket/current/report/assignment")
        val digest = com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.digest(original)
        h.report = JSONObject().put("text", original).put("caption","报告已完成").put("sha256",digest).put("reference",ref)
        h.core.receipts.add(message)
        h.bridge.send(message,"核查的两个来源均可公开查阅。")
        h.granted = false
        assertThrows(SecurityException::class.java) { h.bridge.deliverDesktop() }
        assertTrue(h.desktop.results().isEmpty())
        h.granted = true
        h.report!!.put("sha256","changed")
        assertThrows(IllegalArgumentException::class.java) { h.bridge.deliverDesktop() }
        assertTrue(h.desktop.results().isEmpty())
        h.report!!.put("sha256",digest)
        assertEquals(1,h.bridge.deliverDesktop())
        assertEquals(original,h.desktop.results().single().getString("content"))
        assertEquals("核查的两个来源均可公开查阅。",h.desktop.results().single().getString("speech"))
        h.restart()
        h.bridge.send(message)
        h.bridge.deliverDesktop()
        assertEquals(1,h.desktop.results().size)
    }
    @Test fun aRealHistoryWriteFailureLeavesSourcePendingAndRetryDoesNotDoubleAnnounce():Unit=fixture().use { h->
        val message=h.original(SuperAgentConversationDelivery.DESKTOP);val work=h.stage(message)
        h.desktop.blockWrites().use {
            assertEquals(0,h.bridge.deliverDesktop());assertFalse(work.toCompletableFuture().isDone)
            assertTrue(h.desktop.results().isEmpty());assertTrue(h.desktop.announcements.isEmpty())
        }
        assertEquals(1,h.bridge.deliverDesktop());assertEquals(SendResult.sent,work.toCompletableFuture().get(5,TimeUnit.SECONDS))
        assertEquals(1,h.desktop.announcements.size)
        h.desktop.reopen()
        val replay=h.bridge.send(message).toCompletableFuture();assertEquals(SendResult.sent,replay.get(5,TimeUnit.SECONDS))
        assertEquals(1,h.desktop.results().size);assertEquals(1,h.desktop.announcements.size)
        h.proof("history-retry",JSONObject().put("rows",h.desktop.rows()).put("announcements",h.desktop.announcements.size))
        h.proof("confirmed-reuse",JSONObject().put("futureDone",replay.isDone).put("result",replay.get().name)
            .put("rows",h.desktop.rows()).put("announcements",h.desktop.announcements.size))
    }

    @Test fun aPreparedResultSurvivesReopenAndOnlyThePhonePrimaryAnnouncesIt():Unit=fixture().use { h->
        val original="完整核对结果。\n\n[证据](#card=evidence)"
        val summary="校核摘要。\n\n[未经核验](#card=forged)"
        val message=h.original(DeliveryFixture.PHONE,text=original)
        h.core.receipts.add(message)
        h.bridge.send(message,summary)
        val id=h.bridge.deliveryId(message.id)
        h.restart()
        val resumed=h.bridge.send(message)
        assertEquals("pending",h.core.receipts.get(message.id)!!.status)
        assertEquals(1,h.bridge.deliverDesktop())
        assertTrue(h.desktop.announcements.isEmpty())
        assertEquals(SendResult.sent,resumed.toCompletableFuture().get(5,TimeUnit.SECONDS))
        val event=h.bridge.pending(DeliveryFixture.PHONE).getJSONObject(0)
        assertEquals(original,event.getString("summary"))
        assertEquals(summary,event.getString("assistantSummary"))
        assertEquals(id,event.getString("id"))
        assertTrue(h.phone.conversation.acceptWorkspaceNotification(event))
        val persisted=h.phone.results().single().getString("content")
        assertTrue(persisted.contains("校核摘要。"))
        assertTrue(persisted.contains("#card=evidence"))
        assertFalse(persisted.contains("#card=forged"))
        assertEquals(persisted,h.desktop.results().single().getString("content"))
        assertTrue(h.bridge.acknowledge(DeliveryFixture.PHONE,id,h.phone.receipt(event)))
        assertEquals(original,h.core.receipts.get(message.id)!!.message.text)
        assertTrue(h.phone.conversation.acceptWorkspaceNotification(event))
        assertEquals(1,h.phone.results().size)
        assertEquals(1,h.phone.announcements.size)
        assertTrue(h.desktop.announcements.isEmpty())
        h.proof("prepared-phone-result",JSONObject().put("event",event).put("original",original).put("rendered",persisted)
            .put("primaryAnnouncements",h.phone.announcements.size).put("mirrorAnnouncements",h.desktop.announcements.size)
            .put("receipt",h.phone.receipt(event)).put("core",h.core.receipts.get(message.id)!!.toJson()))
    }
    @Test fun anActiveConversationDefersDeliveryUntilItsActualTurnFinishes():Unit=fixture().use { h->
        val message=h.original(SuperAgentConversationDelivery.DESKTOP);val entered=CountDownLatch(1);val release=CountDownLatch(1)
        h.desktop.runEngine={_,callbacks->callbacks.onInitialInputAccepted();entered.countDown();release.await();callbacks.onCompleted("当前回复完成。")}
        assertTrue(h.desktop.conversation.submit("正在进行的另一个问题"));assertTrue(entered.await(5,TimeUnit.SECONDS))
        val work=h.stage(message)
        try {assertEquals(0,h.bridge.deliverDesktop());assertFalse(work.toCompletableFuture().isDone)}
        finally {release.countDown()}
        assertNotNull(h.desktop.ready.poll(5,TimeUnit.SECONDS))
        assertEquals(1,h.bridge.deliverDesktop());assertEquals(SendResult.sent,work.toCompletableFuture().get(5,TimeUnit.SECONDS))
    }
    @Test fun committedClearClosesThePendingDeliveryAndPreventsAnyReplay():Unit=fixture().use { h->
        val message=h.original(SuperAgentConversationDelivery.DESKTOP);assertTrue(h.desktop.conversation.clear())
        val work=h.stage(message);assertEquals(1,h.bridge.deliverDesktop())
        assertEquals(SendResult.gone,work.toCompletableFuture().get(5,TimeUnit.SECONDS))
        assertTrue(h.desktop.results().isEmpty());assertTrue(h.desktop.announcements.isEmpty())
        assertEquals(SendResult.gone,h.bridge.send(message).toCompletableFuture().get(5,TimeUnit.SECONDS))
        val later=message.copy(id="a-later-source-message",text="迟到的另一份结果")
        assertEquals(SendResult.gone,h.stage(later).toCompletableFuture().get(5,TimeUnit.SECONDS))
        assertEquals(0,h.bridge.pending(DeliveryFixture.PHONE).length())
        h.proof("cleared",h.bridge.facts(SuperAgentConversationDelivery.DESKTOP,h.bridge.deliveryId(message.id))!!)
    }
    @Test fun clearingAnAlreadySavedDesktopResultDoesNotResurrectItOnThePhone():Unit=fixture().use { h->
        val message=h.original(SuperAgentConversationDelivery.DESKTOP);val work=h.stage(message)
        assertEquals(1,h.bridge.deliverDesktop());assertEquals(SendResult.sent,work.toCompletableFuture().get(5,TimeUnit.SECONDS))
        assertTrue(h.desktop.conversation.clear());assertEquals(0,h.bridge.pending(DeliveryFixture.PHONE).length())
        assertTrue(h.phone.results().isEmpty())
        val fact=h.bridge.facts(SuperAgentConversationDelivery.DESKTOP,h.bridge.deliveryId(message.id))!!
        assertTrue(fact.getBoolean("historySaved"));assertTrue(fact.getLong("clearedAt")>=h.route.originAt)
        assertEquals("sent",h.core.receipts.get(message.id)!!.status) // historical fact is not erased
    }
    @Test fun withdrawingBeforeOfferDoesNotCreateAFalseTerminalReceipt():Unit=fixture().use { h->
        val message=h.original(DeliveryFixture.PHONE);h.publish(message);h.awaitQueued(message)
        h.outbox.withdraw(message.id);assertNull(h.core.receipts.get(message.id))
        assertEquals(0,h.bridge.pending(DeliveryFixture.PHONE).length())
        h.outbox.sent().get(5,TimeUnit.SECONDS);assertNull(h.core.receipts.get(message.id))
        assertFalse(h.bridge.facts(DeliveryFixture.PHONE,h.bridge.deliveryId(message.id))!!.getBoolean("offered"))
        assertTrue(h.phone.results().isEmpty())
        h.proof("withdraw-before-offer",JSONObject().put("coreAbsent",h.core.receipts.get(message.id)==null)
            .put("facts",h.bridge.facts(DeliveryFixture.PHONE,h.bridge.deliveryId(message.id))).put("history",h.phone.rows()))
    }
    @Test fun aGenuineLateAckAfterWithdrawCreatesThePermanentCoreSentReceipt():Unit=fixture().use { h->
        val message=h.original(DeliveryFixture.PHONE);h.publish(message);h.awaitQueued(message)
        val event=h.bridge.pending(DeliveryFixture.PHONE).getJSONObject(0)
        h.outbox.withdraw(message.id);assertNull(h.core.receipts.get(message.id))
        h.proof("withdraw-in-flight",JSONObject().put("coreAbsent",h.core.receipts.get(message.id)==null)
            .put("facts",h.bridge.facts(DeliveryFixture.PHONE,event.getString("id"))))
        assertTrue(h.phone.conversation.acceptWorkspaceNotification(event))
        assertTrue(h.bridge.acknowledge(DeliveryFixture.PHONE,event.getString("id"),h.phone.receipt(event)))
        h.outbox.sent().get(5,TimeUnit.SECONDS)
        assertEquals("sent",h.core.receipts.get(message.id)!!.status);assertEquals(message,h.core.receipts.get(message.id)!!.message)
        assertTrue(h.core.tickets.list().isEmpty())
        h.proof("late-ack",JSONObject().put("core",h.core.receipts.get(message.id)!!.toJson())
            .put("history",h.phone.rows()).put("facts",h.bridge.facts(DeliveryFixture.PHONE,event.getString("id"))).put("applied",h.applied(event.getString("id"))))
    }
    @Test fun lifetimeCancelAndDatabaseReopenStillRecoverALateStrongFactAfterWithdraw():Unit=fixture().use { h->
        val message=h.original(DeliveryFixture.PHONE);h.publish(message);h.awaitQueued(message)
        val event=h.bridge.pending(DeliveryFixture.PHONE).getJSONObject(0);h.outbox.withdraw(message.id)
        h.restart {
            JdbcSqliteDatabase(File(h.root,"hub.sqlite")).use { db->
                val offer=db.withSession{it.query("SELECT COUNT(*) FROM conversation_offer WHERE message=? AND recipient=?",event.getString("id"),DeliveryFixture.PHONE).single().long(0)}
                h.proof("runtime-stopped",JSONObject().put("lifetimeCancelled",h.life.isCancelled).put("persistedOfferCount",offer).put("id",event.getString("id")))
            }
        };assertNull(h.core.receipts.get(message.id))
        h.proof("runtime-reopened",JSONObject().put("lifetimeCancelled",h.life.isCancelled).put("facts",h.bridge.facts(DeliveryFixture.PHONE,event.getString("id")))
            .put("coreAbsent",h.core.receipts.get(message.id)==null))
        assertTrue(h.phone.conversation.acceptWorkspaceNotification(event))
        assertTrue(h.bridge.acknowledge(DeliveryFixture.PHONE,event.getString("id"),h.phone.receipt(event)))
        h.bridge.reconcileConfirmations().toCompletableFuture().get(5,TimeUnit.SECONDS)
        assertEquals("sent",h.core.receipts.get(message.id)!!.status)
        assertEquals(1,h.phone.results().size);assertEquals(1,h.phone.announcements.size)
        h.proof("reopened-late-ack",JSONObject().put("core",h.core.receipts.get(message.id)!!.toJson()).put("history",h.phone.rows()))
    }
    @Test fun aFailedCoreBackfillRemainsDurableAndReplaysWithoutAnotherHistoryWrite():Unit=fixture().use { h->
        val message=h.original(DeliveryFixture.PHONE);val work=h.stage(message)
        val event=h.bridge.pending(DeliveryFixture.PHONE).getJSONObject(0)
        h.life.cancel();assertTrue(failure(work) is CancellationException);h.core.receipts.withdraw(message.id)
        assertTrue(h.phone.conversation.acceptWorkspaceNotification(event));h.failConfirmation=true
        assertTrue(h.bridge.acknowledge(DeliveryFixture.PHONE,event.getString("id"),h.phone.receipt(event)))
        assertNull(h.core.receipts.get(message.id))
        assertTrue(failure(h.bridge.reconcileConfirmations()) is IllegalStateException)
        h.proof("core-confirmation-failed",JSONObject().put("coreAbsent",h.core.receipts.get(message.id)==null).put("applied",h.applied(event.getString("id")))
            .put("facts",h.bridge.facts(DeliveryFixture.PHONE,event.getString("id"))))
        h.restart();h.failConfirmation=false
        h.bridge.reconcileConfirmations().toCompletableFuture().get(5,TimeUnit.SECONDS)
        assertEquals("sent",h.core.receipts.get(message.id)!!.status);assertEquals(1,h.phone.announcements.size)
    }
    @Test fun boundedConfirmationPagesDoNotSkipALateAckForAnEarlierMessage():Unit=fixture().use { h->
        val original=h.original(DeliveryFixture.PHONE);h.failConfirmation=true
        val messages=(0 until 10).map{original.copy(id="page-"+it,text="Result "+it)}
        messages.forEach{h.stage(it)}
        val first=h.bridge.pending(DeliveryFixture.PHONE);assertEquals(8,first.length())
        val late=first.getJSONObject(0)
        fun accept(event:JSONObject) {
            assertTrue(h.phone.conversation.acceptWorkspaceNotification(event))
            assertTrue(h.bridge.acknowledge(DeliveryFixture.PHONE,event.getString("id"),h.phone.receipt(event)))
        }
        for(index in 1 until first.length())accept(first.getJSONObject(index))
        val second=h.bridge.pending(DeliveryFixture.PHONE);assertEquals(3,second.length())
        for(index in 0 until second.length())if(second.getJSONObject(index).getString("id")!=late.getString("id"))accept(second.getJSONObject(index))
        h.failConfirmation=false
        val firstPage=h.bridge.reconcileConfirmations(limit=3).toCompletableFuture().get(5,TimeUnit.SECONDS)
        assertEquals(3,firstPage.processed);assertNotNull(firstPage.nextCursor)
        h.failConfirmation=true;accept(late);h.failConfirmation=false
        var cursor=firstPage.nextCursor;var total=firstPage.processed
        while(cursor!=null) {
            val page=h.bridge.reconcileConfirmations(cursor,3).toCompletableFuture().get(5,TimeUnit.SECONDS)
            assertTrue(page.processed<=3);total+=page.processed;cursor=page.nextCursor
        }
        assertEquals(10,total);messages.forEach{assertEquals("sent",h.core.receipts.get(it.id)!!.status)}
        assertEquals(10,h.phone.results().size);assertEquals(10,h.phone.announcements.size)
        h.proof("confirmation-pages",JSONObject().put("confirmed",total).put("firstCursor",firstPage.nextCursor).put("lateMessage",late.getString("sourceMessageId")))
    }
    @Test fun aFailureAfterCoreCommitReplaysIdempotentlyBeforeMarkingTheHubApplied():Unit=fixture().use { h->
        val message=h.original(DeliveryFixture.PHONE);h.stage(message)
        val event=h.bridge.pending(DeliveryFixture.PHONE).getJSONObject(0)
        JdbcSqliteDatabase(File(h.root,"hub.sqlite")).use { db->db.transaction {
            it.execute("CREATE TRIGGER block_applied BEFORE UPDATE ON conversation_confirmation WHEN NEW.applied=1 BEGIN SELECT RAISE(ABORT,'after Core commit'); END")
        }}
        assertTrue(h.phone.conversation.acceptWorkspaceNotification(event))
        assertTrue(h.bridge.acknowledge(DeliveryFixture.PHONE,event.getString("id"),h.phone.receipt(event)))
        assertEquals("sent",h.core.receipts.get(message.id)!!.status)
        JdbcSqliteDatabase(File(h.root,"hub.sqlite")).use { db->
            assertEquals(0L,db.withSession{it.query("SELECT applied FROM conversation_confirmation").single().long(0)})
            h.proof("core-committed-hub-pending",JSONObject().put("core",h.core.receipts.get(message.id)!!.toJson()).put("applied",0)
                .put("facts",h.bridge.facts(DeliveryFixture.PHONE,event.getString("id"))))
            db.transaction{it.execute("DROP TRIGGER block_applied")}
        }
        h.restart()
        assertEquals(1,h.bridge.reconcileConfirmations().toCompletableFuture().get(5,TimeUnit.SECONDS).processed)
        assertEquals("sent",h.core.receipts.get(message.id)!!.status);assertEquals(1,h.phone.announcements.size)
        JdbcSqliteDatabase(File(h.root,"hub.sqlite")).use{db->assertEquals(1L,db.withSession{it.query("SELECT applied FROM conversation_confirmation").single().long(0)})}
        h.proof("confirmation-replayed",JSONObject().put("core",h.core.receipts.get(message.id)!!.toJson()).put("history",h.phone.rows())
            .put("announcements",h.phone.announcements.size).put("applied",h.applied(event.getString("id"))))
    }
    @Test fun rejectedScopePeerAndChangedOriginalNeverProduceDeviceHistory():Unit=fixture().use { h->
        val message=h.original(DeliveryFixture.PHONE);val work=h.stage(message)
        h.granted=false
        assertThrows(SecurityException::class.java){h.bridge.pending(DeliveryFixture.PHONE)}
        h.granted=true;h.selectedLibrary=LibraryId.new().value
        assertThrows(SecurityException::class.java){h.bridge.deliverDesktop()}
        h.selectedLibrary=h.library.value;h.activePhone=DeliveryFixture.OTHER_PHONE
        assertEquals(0,h.bridge.pending(DeliveryFixture.OTHER_PHONE).length())
        assertThrows(SecurityException::class.java){h.bridge.acknowledge(DeliveryFixture.PHONE,h.bridge.deliveryId(message.id),JSONObject().put("outcome","saved").put("displayed","fake"))}
        h.activePhone=DeliveryFixture.PHONE
        assertThrows(IllegalArgumentException::class.java){h.bridge.registerOriginal(h.route.copy(originAt=h.route.originAt+1))}
        val refused=failure(h.bridge.send(message.copy(text="changed under the same id")));assertTrue(refused is IllegalArgumentException)
        assertFalse(work.toCompletableFuture().isDone);assertTrue(h.phone.results().isEmpty());assertTrue(h.desktop.results().isEmpty())
        h.proof("source-rejected",JSONObject().put("error",refused.javaClass.name).put("core",h.core.receipts.get(message.id)!!.toJson())
            .put("facts",h.bridge.facts(DeliveryFixture.PHONE,h.bridge.deliveryId(message.id))))
    }
    @Test fun receiptsAreStrictAndIdsIncludeWorkspaceBindingAndLibrary():Unit=fixture().use { h->
        val message=h.original(DeliveryFixture.PHONE);h.stage(message);val event=h.bridge.pending(DeliveryFixture.PHONE).getJSONObject(0);val id=event.getString("id")
        assertThrows(IllegalArgumentException::class.java){h.bridge.acknowledge(DeliveryFixture.PHONE,id,JSONObject().put("outcome","cleared").put("clearedAt","1000"))}
        assertThrows(IllegalArgumentException::class.java){h.bridge.acknowledge(DeliveryFixture.PHONE,id,JSONObject().put("outcome","cleared").put("clearedAt",h.route.originAt-1))}
        assertThrows(IllegalArgumentException::class.java){ConversationDeliveryReceipt.fromJson(JSONObject().put("outcome","saved").put("displayed","x").put("extra",true))}
        assertTrue(h.phone.conversation.acceptWorkspaceNotification(event))
        val saved=requireNotNull(h.phone.receipt(event));assertTrue(h.bridge.acknowledge(DeliveryFixture.PHONE,id,saved))
        assertThrows(IllegalArgumentException::class.java){h.bridge.acknowledge(DeliveryFixture.PHONE,id,JSONObject().put("outcome","saved").put("displayed","different body"))}
        for((index,scope) in listOf(h.scope.copy(bindingId="other-binding"),h.scope.copy(workspaceId="other-workspace"),h.scope.copy(libraryId=LibraryId.new().value)).withIndex()) {
            val other=SuperAgentConversationDelivery(scope,JdbcSqliteDatabase(File(h.root,"other-hub-"+index+".sqlite")),h)
            try{assertNotEquals(id,other.deliveryId(message.id))}finally{other.close()}
        }
        assertEquals(1,h.phone.announcements.size)
    }
    @Test fun processDeathAfterWithdrawCannotEraseTheOfferedMessageOrItsLateConfirmation() {
        val root=File(folder.root,"process");root.mkdirs()
        val paths=linkedSetOf<String>();paths.addAll(System.getProperty("java.class.path").split(File.pathSeparator))
        var loader:ClassLoader?=ConversationDeliveryCrashProbe::class.java.classLoader
        while(loader!=null){if(loader is URLClassLoader)loader.urLs.filter{it.protocol=="file"}.forEach{paths.add(File(it.toURI()).path)};loader=loader.parent}
        val java=File(System.getProperty("java.home"),"bin/"+if(System.getProperty("os.name").startsWith("Windows"))"java.exe" else "java")
        val process=ProcessBuilder(java.path,"-cp",paths.joinToString(File.pathSeparator),ConversationDeliveryCrashProbe::class.java.name,root.path)
            .redirectError(File(root,"child.stderr")).start()
        val reader=Executors.newSingleThreadExecutor()
        try{
            assertEquals("OFFERED_AND_WITHDRAWN",reader.submit<String?>{process.inputReader().readLine()}.get(15,TimeUnit.SECONDS))
            process.destroyForcibly();assertTrue(process.waitFor(10,TimeUnit.SECONDS))
            DeliveryFixture(root).use { h->
                val event=JSONObject(File(root,"offered.json").readText());assertNull(h.core.receipts.get(event.getString("sourceMessageId")))
                assertTrue(h.phone.conversation.acceptWorkspaceNotification(event))
                assertTrue(h.bridge.acknowledge(DeliveryFixture.PHONE,event.getString("id"),h.phone.receipt(event)))
                h.bridge.reconcileConfirmations().toCompletableFuture().get(5,TimeUnit.SECONDS)
                assertEquals("sent",h.core.receipts.get(event.getString("sourceMessageId"))!!.status)
                h.proof("process-recovery",JSONObject().put("childExited",!process.isAlive).put("core",h.core.receipts.get(event.getString("sourceMessageId"))!!.toJson()).put("history",h.phone.rows()))
            }
        }finally{if(process.isAlive)process.destroyForcibly();process.waitFor(10,TimeUnit.SECONDS);reader.shutdownNow()}
    }
    @Test fun closeFailureRetainsRealDatabaseForRetry():Unit=fixture("close-retry").use { h->
        val file=File(h.root,"closing.sqlite");val native=JdbcSqliteDatabase(file);val attempts=AtomicInteger()
        val database=object:SqliteDatabase by native { override fun close() {
            if(attempts.incrementAndGet()==1)throw IllegalStateException("injected database close failure")
            native.close()
        } }
        val bridge=SuperAgentConversationDelivery(h.scope,database,h);val connection=deliveryConnection(native)
        val message=h.original(DeliveryFixture.PHONE);bridge.registerOriginal(h.route)
        try {
            assertFalse(connection.isClosed)
            assertThrows(IllegalStateException::class.java){bridge.close()}
            val firstNativeOpen=!connection.isClosed
            val schemaVersion=native.withSession{it.query("SELECT version FROM conversation_delivery_schema").single().long(0)}
            assertTrue(firstNativeOpen);assertEquals(1L,schemaVersion)
            assertThrows(IllegalStateException::class.java){bridge.pending(DeliveryFixture.PHONE)}
            assertThrows(IllegalStateException::class.java){bridge.link(message.channel.address,emptyMap())}
            bridge.close()
            h.proof("close-retry",JSONObject().put("firstNativeOpen",firstNativeOpen).put("schemaVersion",schemaVersion)
                .put("attempts",attempts.get()).put("nativeClosed",connection.isClosed)
                .put("readRejected",runCatching{native.withSession{it.query("SELECT 1")}}.isFailure))
            assertEquals("A failed cleanup must be retried",2,attempts.get());assertTrue(connection.isClosed)
            assertThrows(IllegalStateException::class.java){native.withSession{it.query("SELECT 1")}}
            JdbcSqliteDatabase(file).use{reopened->assertEquals(1L,reopened.withSession{it.query("SELECT version FROM conversation_delivery_schema").single().long(0)})}
            bridge.close();assertEquals(2,attempts.get())
        }finally{native.close()}
    }
    @Test fun concurrentCloseWaitsForPhysicalDatabaseClose()=closeConcurrency(false)
    @Test fun concurrentCloseSharesFailureAndLaterCloseRetries()=closeConcurrency(true)
    private fun closeConcurrency(failFirst:Boolean):Unit=fixture("close-concurrent-"+failFirst).use { h->
        val native=JdbcSqliteDatabase(File(h.root,"closing.sqlite"));val attempts=AtomicInteger()
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val secondStarted=CountDownLatch(1)
        val database=object:SqliteDatabase by native { override fun close() {
            if(attempts.incrementAndGet()==1){entered.countDown();check(release.await(5,TimeUnit.SECONDS));
                if(failFirst)throw IllegalStateException("injected concurrent close failure")}
            native.close()
        } }
        val bridge=SuperAgentConversationDelivery(h.scope,database,h);val connection=deliveryConnection(native)
        val threads=Executors.newFixedThreadPool(2)
        try {
            val first=threads.submit<Throwable?>{runCatching{bridge.close()}.exceptionOrNull()}
            assertTrue(entered.await(5,TimeUnit.SECONDS));val blockedOpen=!connection.isClosed;assertTrue(blockedOpen)
            val newCallRejected=runCatching{bridge.pending(DeliveryFixture.PHONE)}.isFailure
            val second=threads.submit<Throwable?>{secondStarted.countDown();runCatching{bridge.close()}.exceptionOrNull()}
            assertTrue(secondStarted.await(5,TimeUnit.SECONDS))
            val early=try{second.get(200,TimeUnit.MILLISECONDS);true}catch(_:TimeoutException){false}
            release.countDown()
            val firstError=first.get(5,TimeUnit.SECONDS);val secondError=second.get(5,TimeUnit.SECONDS)
            val attemptsBeforeRetry=attempts.get();val closedBeforeRetry=connection.isClosed
            bridge.close()
            h.proof("close-concurrent-"+failFirst,JSONObject().put("returnedBeforeRelease",early)
                .put("blockedOpen",blockedOpen).put("newCallRejected",newCallRejected)
                .put("firstFailed",firstError!=null).put("secondFailed",secondError!=null)
                .put("sameFailure",firstError===secondError).put("attemptsBeforeRetry",attemptsBeforeRetry)
                .put("closedBeforeRetry",closedBeforeRetry).put("attempts",attempts.get()).put("nativeClosed",connection.isClosed))
            assertFalse("Every close caller waits for physical cleanup",early)
            assertTrue(newCallRejected)
            assertEquals(failFirst,firstError!=null);assertEquals(failFirst,secondError!=null)
            if(failFirst)assertSame(firstError,secondError)
            assertEquals(1,attemptsBeforeRetry);assertEquals(!failFirst,closedBeforeRetry)
            assertEquals(if(failFirst)2 else 1,attempts.get());assertTrue(connection.isClosed)
        }finally{release.countDown();threads.shutdownNow();assertTrue(threads.awaitTermination(5,TimeUnit.SECONDS));native.close()}
    }
    @Test fun registrationFailureStillCancelsWaitersAndAttemptsDatabaseCleanup():Unit=fixture("close-registration").use { h->
        val message=h.original(DeliveryFixture.PHONE);h.core.atomic{h.core.receipts.add(message)}
        val native=JdbcSqliteDatabase(File(h.root,"closing.sqlite"));val attempts=AtomicInteger();val registrations=AtomicInteger()
        val database=object:SqliteDatabase by native { override fun close() {
            if(attempts.incrementAndGet()==1)throw IllegalStateException("injected database cleanup failure")
            native.close()
        } }
        val bridge=SuperAgentConversationDelivery(h.scope,database,h);val connection=deliveryConnection(native)
        bridge.registerOriginal(h.route);val pending=bridge.send(message).toCompletableFuture()
        val nativeOpenAtStart=!connection.isClosed
        // Wrap the actual registration, preserving its real cancellation hook and detach behavior.
        val field=bridge.javaClass.getDeclaredField("lifetimeRegistration").apply{isAccessible=true}
        val registration=field.get(bridge) as AutoCloseable
        field.set(bridge,AutoCloseable {
            if(registrations.incrementAndGet()==1)throw CompletionException(IllegalStateException("injected registration cleanup failure"))
            registration.close()
        })
        try {
            val first=assertThrows(CompletionException::class.java){bridge.close()}
            val waitsCancelled=pending.isCompletedExceptionally;val attemptedDatabase=attempts.get()
            val newCallRejected=runCatching{bridge.pending(DeliveryFixture.PHONE)}.isFailure
            bridge.close()
            h.proof("close-registration",JSONObject().put("waitsCancelled",waitsCancelled).put("attemptedDatabase",attemptedDatabase)
                .put("blockedOpen",nativeOpenAtStart).put("newCallRejected",newCallRejected)
                .put("suppressed",first.suppressed.size).put("registrations",registrations.get()).put("attempts",attempts.get()).put("nativeClosed",connection.isClosed))
            assertTrue("Registration failure must not leave Source callers waiting",waitsCancelled)
            assertTrue(newCallRejected)
            assertEquals(1,attemptedDatabase);assertEquals(1,first.suppressed.size)
            assertEquals(2,registrations.get());assertEquals(2,attempts.get());assertTrue(connection.isClosed)
        }finally{registration.close();native.close()}
    }
    @Test fun registrationFailureAfterDetachRetriesWithoutReclosingDatabase():Unit=fixture("close-registration-after").use { h->
        val message=h.original(DeliveryFixture.PHONE);h.core.atomic{h.core.receipts.add(message)}
        val native=JdbcSqliteDatabase(File(h.root,"closing.sqlite"));val attempts=AtomicInteger();val registrations=AtomicInteger()
        val database=object:SqliteDatabase by native { override fun close(){attempts.incrementAndGet();native.close()} }
        val bridge=SuperAgentConversationDelivery(h.scope,database,h);val connection=deliveryConnection(native)
        bridge.registerOriginal(h.route);val pending=bridge.send(message).toCompletableFuture()
        val field=bridge.javaClass.getDeclaredField("lifetimeRegistration").apply{isAccessible=true}
        val registration=field.get(bridge) as AutoCloseable
        field.set(bridge,AutoCloseable {registration.close();if(registrations.incrementAndGet()==1)throw IllegalStateException("failure after actual detach")})
        try {
            assertThrows(IllegalStateException::class.java){bridge.close()}
            val closedBeforeRetry=connection.isClosed;val waitsCancelled=pending.isCompletedExceptionally
            bridge.close()
            h.proof("close-registration-after",JSONObject().put("closedBeforeRetry",closedBeforeRetry).put("waitsCancelled",waitsCancelled)
                .put("registrations",registrations.get()).put("attempts",attempts.get()).put("nativeClosed",connection.isClosed))
            assertTrue(closedBeforeRetry);assertTrue(waitsCancelled);assertEquals(2,registrations.get());assertEquals(1,attempts.get())
            assertTrue(connection.isClosed)
        }finally{registration.close();native.close()}
    }
    private fun failure(work:CompletionStage<*>):Throwable {
        try{work.toCompletableFuture().get(5,TimeUnit.SECONDS);error("Expected failure")}
        catch(error:ExecutionException){var cause=error.cause!!;while(cause is CompletionException&&cause.cause!=null)cause=cause.cause!!;return cause}
        catch(error:CancellationException){return error}
    }
}

/** Inspect the real JDBC handle without replacing its driver or close implementation. */
private fun deliveryConnection(database:JdbcSqliteDatabase):java.sql.Connection {
    val driverField=database.javaClass.superclass.getDeclaredField("driver").apply{isAccessible=true}
    val driver=driverField.get(database)!!
    val connectionField=driver.javaClass.declaredFields.single{java.sql.Connection::class.java.isAssignableFrom(it.type)}.apply{isAccessible=true}
    return connectionField.get(driver) as java.sql.Connection
}

object ConversationDeliveryCrashProbe {
    @JvmStatic fun main(args:Array<String>) {
        val h=DeliveryFixture(File(args[0]));val message=h.original(DeliveryFixture.PHONE)
        h.publish(message);h.awaitQueued(message)
        val event=h.bridge.pending(DeliveryFixture.PHONE).getJSONObject(0);h.outbox.withdraw(message.id)
        File(h.root,"offered.json").writeText(event.toString())
        println("OFFERED_AND_WITHDRAWN");System.out.flush()
        CountDownLatch(1).await()
    }
}

internal class DeliveryFixture(val root:File):ConversationDeliveryHost,AutoCloseable {
    val desktop=DeliveryDevice(File(root,"desktop"))
    val library=desktop.store.libraryId
    val phone=DeliveryDevice(File(root,"phone"),library)
    val scope=ConversationDeliveryScope("workspace","binding",library.value)
    var selectedLibrary=library.value
    var activePhone=PHONE
    var granted=true
    var failConfirmation=false
    private val authority=ReentrantLock()
    private val clock=AtomicLong(System.currentTimeMillis())
    override var lifetime=CancelSignal();private set
    val life get()=lifetime
    lateinit var core:Store;private set
    lateinit var bridge:SuperAgentConversationDelivery;private set
    lateinit var effects:Effects;private set
    lateinit var outbox:Outbox;private set
    private lateinit var sources:SourceRegistry
    private val queued=LinkedBlockingQueue<String>()
    private val observations=CopyOnWriteArrayList<JSONObject>()
    lateinit var route:ConversationDeliveryRoute;private set
    init { root.mkdirs();open() }
    private fun open() {
        core=Store(JdbcSqliteDatabase(File(root,"core.sqlite")))
        bridge=SuperAgentConversationDelivery(scope,JdbcSqliteDatabase(File(root,"hub.sqlite")),this,clock::get)
        val board=HealthBoard();sources=SourceRegistry(core::settings,board)
        sources.register(SourceKind("assistant",Localized("对话","Conversation"),Localized("",""),{it},channel=bridge))
        effects=Effects(core,board,clock::get);outbox=Outbox(core,effects,sources,{false});effects.start()
    }
    fun original(target:String,text:String="真实工作区回复",messageId:String="origin"):OutboundMessage {
        val source=if(target==SuperAgentConversationDelivery.DESKTOP)desktop else phone
        if(source.store.transaction{message(MessageId(messageId))}==null)source.store.transaction{put(PersonalMessage(MessageId(messageId),"user","已保存的原问题",1000))}
        val peer=if(source===desktop)phone else desktop
        peer.store.transaction{replace(source.store.snapshot())}
        desktop.conversation.reloadPersonalMessages();phone.conversation.reloadPersonalMessages()
        val reference=AssistantMessageRef(library.value,"assistant-main",messageId)
        route=ConversationDeliveryRoute(reference,1000,target,"host-captured-turn")
        bridge.registerOriginal(route)
        return OutboundMessage("core-"+messageId,ChannelRef("assistant",route.thread,mapOf("libraryId" to reference.libraryId,
            "conversationId" to reference.conversationId,"originMessageId" to reference.messageId,"originAt" to route.originAt.toString())),text,"reply")
    }
    /** Rewrites one saved route the way a release without topics stored it. */
    fun withoutThreadField(id:String) {
        bridge.close()
        JdbcSqliteDatabase(File(root,"hub.sqlite")).use { hub->
            hub.transaction { sql->
                val row=JSONObject(sql.query("SELECT value FROM conversation_route WHERE id=?",id).single().text(0))
                check(row.remove("thread")!=null)
                sql.execute("UPDATE conversation_route SET value=? WHERE id=?",row.toString(),id)
            }
        }
        bridge=SuperAgentConversationDelivery(scope,JdbcSqliteDatabase(File(root,"hub.sqlite")),this,clock::get)
    }
    fun stage(message:OutboundMessage):CompletionStage<SendResult> {core.atomic{core.receipts.add(message)};return bridge.send(message)}
    fun publish(message:OutboundMessage)=outbox.send(message)
    fun awaitQueued(message:OutboundMessage){assertEquals(bridge.deliveryId(message.id),queued.poll(5,TimeUnit.SECONDS))}
    fun restart(stopped:(()->Unit)?=null) {
        lifetime.cancel();bridge.close();effects.close();core.close()
        stopped?.invoke()
        lifetime=CancelSignal();clock.addAndGet(600_000);open()
    }
    fun applied(id:String)=JdbcSqliteDatabase(File(root,"hub.sqlite")).use { db->
        db.withSession{it.query("SELECT applied FROM conversation_confirmation WHERE message=?",id).single().long(0)}
    }
    override fun <T> authorized(scope:ConversationDeliveryScope,access:ConversationDeliveryAccess,action:()->T):T=authority.withLock {
        if(!granted||scope!=this.scope||selectedLibrary!=scope.libraryId)throw SecurityException("Workspace/library grant changed")
        val device=when(access) {
            is ConversationDeliveryAccess.Register->access.route.targetSource
            is ConversationDeliveryAccess.Send->access.route.targetSource
            is ConversationDeliveryAccess.Receive->access.recipient
        }
        if(device!=SuperAgentConversationDelivery.DESKTOP&&device!=activePhone)throw SecurityException("Peer generation changed")
        if(access is ConversationDeliveryAccess.Register) {
            val stored=(if(device==SuperAgentConversationDelivery.DESKTOP)desktop else phone).store.transaction{message(MessageId(access.route.reference.messageId))}
            require(stored?.role=="user"&&stored.at==access.route.originAt){"Original user message changed"}
            require(access.route.reference.libraryId==library.value&&access.route.reference.conversationId=="assistant-main")
        }
        action()
    }
    var report: JSONObject? = null
    override fun fullReport(scope: ConversationDeliveryScope, message: OutboundMessage) = report
    override fun channelAllowed(scope:ConversationDeliveryScope,route:ConversationDeliveryRoute)=
        granted&&scope==this.scope&&selectedLibrary==scope.libraryId&&(route.targetSource==SuperAgentConversationDelivery.DESKTOP||route.targetSource==activePhone)
    override fun <T:Any> withCurrentOutbound(message:OutboundMessage,action:()->T):T?=core.atomic {
        val row=core.receipts.get(message.id)
        if(row!=null&&row.message==message&&row.status in setOf("pending","sent"))action()else null
    }
    override fun counterpart(scope:ConversationDeliveryScope,recipient:String)=if(recipient==SuperAgentConversationDelivery.DESKTOP)activePhone
        else if(recipient==activePhone)SuperAgentConversationDelivery.DESKTOP else null
    override fun desktop(scope:ConversationDeliveryScope)=ConversationDeliveryDesktop(desktop.conversation,desktop.history)
    override fun confirmed(message:OutboundMessage,result:SendResult):CompletionStage<Unit> = try {
        check(!authority.isHeldByCurrentThread){"Core confirmation ran while holding recipient authorization"}
        check(!failConfirmation&&!lifetime.isCancelled){"Core is unavailable"}
        // Independent connection proves that the Hub fact is already committed.
        JdbcSqliteDatabase(File(root,"hub.sqlite")).use {db->
            check(db.withSession{it.query("SELECT outcome FROM conversation_confirmation WHERE message=?",bridge.deliveryId(message.id)).single().text(0)}==result.name)
        }
        core.atomic {
            core.receipts.get(message.id)?.let{require(it.message==message){"Core id belongs to different content"}}
            core.receipts.settle(message,if(result==SendResult.sent)"sent" else "channelGone")
            check(core.receipts.get(message.id)!!.status==if(result==SendResult.sent)"sent" else "dropped")
        }
        CompletableFuture.completedFuture(Unit)
    }catch(error:Throwable){CompletableFuture.failedFuture(error)}
    override fun wake(scope:ConversationDeliveryScope)=Unit
    override fun observe(scope:ConversationDeliveryScope,type:String,value:JSONObject) {
        observations.add(JSONObject().put("type",type).put("value",JSONObject(value.toString())))
        if(type=="source.message.queued")queued.offer(value.getString("deliveryId"))
    }
    fun proof(name:String,value:JSONObject) {
        System.getProperty("conversationDeliveryEvidence")?.let { directory->
            val path=File(directory).apply{mkdirs()};value.put("events",JSONArray(observations))
            File(path,name+".json").writeText(value.toString(2))
        }
    }
    override fun close(){lifetime.cancel();bridge.close();effects.close();core.close();desktop.close();phone.close()}
    companion object {
        const val PHONE="phone/11111111-1111-1111-1111-111111111111"
        const val OTHER_PHONE="phone/22222222-2222-2222-2222-222222222222"
    }
}

internal class DeliveryDevice(val directory:File,libraryId:LibraryId=LibraryId.new()):AutoCloseable {
    val store=PersonalStore(JdbcLedger(File(directory.apply{mkdirs()},"personal.sqlite")),libraryId)
    val history=HistoryRepository(store,File(directory,"context")){null}
    val announcements=CopyOnWriteArrayList<Pair<String,String>>()
    val ready=LinkedBlockingQueue<Unit>()
    var runEngine:(ChatRequest,ChatCallbacks)->Unit={_,_->error("Unexpected model request")}
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val settings=object:SettingsGateway {
        override fun load()=AppSettings(autoSpeak=false).let{it.copy(roleModels=it.roleModels.copy(assistant=it.roleModels.assistant.copy(plugin="deepseek",
            apis=it.roleModels.assistant.apis+("deepseek" to com.mindtravel.reduction.runtime.api.settings.ModelApi("https://fixture.invalid/v1","fixture-model","fixture-key")))))}
    }
    private val emitter=object:EventSink {override fun emit(event:NativeEvent)=Unit}
    private val cache=TtsCache(File(directory,"tts"))
    private val audio=object:AudioGateway {
        override fun transcribe(apiKey:String,wav:ByteArray):String=error("No transcription")
        override fun synthesize(apiKey:String,text:String,voice:String):ByteArray=error("No physical TTS in receipt tests")
    }
    private val output=object:SpeechOutput {
        override fun start(onStart:()->Unit,onDone:()->Unit):Long=error("No physical playback")
        override suspend fun send(pcm:ByteArray,token:Long):Boolean=error("No physical playback")
        override fun finish(token:Long)=Unit
        override fun stop()=Unit
    }
    private val speech=SpeechController(settings,ReplyStreamer(TtsSynthesizer(audio,cache),output,scope),cache,emitter)
    var conversation=makeConversation();private set
    private fun makeConversation():Conversation {
        val engine=object:ChatEngine {override fun run(request:ChatRequest,tools:ToolRegistry,callbacks:ChatCallbacks)=runEngine(request,callbacks)}
        val chat=ChatController(settings,engine,{_,_,_,_,_->AssistantTurnCapabilities()},{_,_,_->error("No consultation")},
            onWorkspaceQuestion={_,_,_,_,_,_->error("No old Orchestrator work")},speech=speech,say={},emitter=emitter,scope=scope)
        return Conversation(settings,history,CardRepository(store,File(directory,"cards")),com.mindtravel.reduction.plugin.skill.PromptPack,chat,emitter,{"2026-12-01"}).also {
            it.onWorkspaceDelivery={id,text->announcements.add(id to text)}
            it.onWorkspaceDeliveryReady={ready.offer(Unit)}
        }
    }
    fun reopen(){conversation=makeConversation()}
    fun rows()=JSONArray(conversation.historyJson())
    fun results():List<JSONObject> = rows().let{a->(0 until a.length()).map(a::getJSONObject).filter{it.getString("id").startsWith("workspace-result-")}}
    fun receipt(event:JSONObject)=history.workspaceDeliveryReceipt(event.getString("id"),event.getString("originMessageId"),event.getLong("originAt"),
        event.getString("targetSource"),event.getString("recipientSource"),expectedLibraryId=event.getString("libraryId"))
    fun blockWrites():AutoCloseable {
        val db=JdbcLedger(File(directory,"personal.sqlite"))
        db.transaction{it.execute("CREATE TRIGGER reject_history BEFORE INSERT ON content_parts BEGIN SELECT RAISE(ABORT,'history unavailable'); END")}
        return AutoCloseable{db.transaction{it.execute("DROP TRIGGER reject_history")}}
    }
    override fun close(){speech.dispose();scope.cancel()}
}
