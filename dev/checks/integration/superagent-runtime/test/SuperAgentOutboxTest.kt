package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ChannelDelivery
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.EffectKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Outbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SendResult
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.*

class SuperAgentOutboxTest {
    @get:Rule val directory = TemporaryFolder()
    private fun message(id: String, thread: String = "conversation") =
        OutboundMessage(id, ChannelRef("assistant",thread,mapOf("message" to id)), id, "reply", "ticket")
    private class Source : ChannelDelivery {
        val enabled = AtomicBoolean(true)
        val allowed = AtomicBoolean(true)
        val sent = CopyOnWriteArrayList<OutboundMessage>()
        var handler: (OutboundMessage) -> CompletionStage<SendResult> = { CompletableFuture.completedFuture(SendResult.sent) }
        var validate: (OutboundMessage) -> Unit = {}
        override fun enabled(source: String) = enabled.get()
        override fun channelAllowed(channel: ChannelRef) = allowed.get()
        override fun send(message: OutboundMessage): CompletionStage<SendResult> { sent.add(message); return handler(message) }
        override fun validateOutgoing(message: OutboundMessage) = validate(message)
    }
    @Test fun pausedMessagesRemainPendingUntilResume() = EffectFixture(File(directory.root,"db")).use { h ->
        val paused = AtomicBoolean(true); val source = Source()
        val box = Outbox(h.store,h.effects,source,paused::get)
        h.effects.start(); box.send(message("a")); await(box.sent())
        assertEquals("pending",box.status("a")); assertTrue(source.sent.isEmpty())
        paused.set(false); await(box.sent())
        assertEquals("sent",box.status("a")); assertEquals(listOf("a"),source.sent.map { it.id })
    }
    @Test fun missingSourceWaitsAndRegistrationResumesDelivery() = EffectFixture(File(directory.root,"db")).use { h ->
        val source = Source().apply { enabled.set(false) }; val box = Outbox(h.store,h.effects,source) { false }
        h.effects.start(); box.send(message("a")); await(box.sent())
        assertEquals("pending",box.status("a")); assertEquals(0L,h.row("reply","a").getValue("attempts"))
        source.enabled.set(true); h.clock.addAndGet(5000); await(box.sent())
        assertEquals("sent",box.status("a")); assertEquals(1,source.sent.size)
    }
    @Test fun sentReceiptPreventsDuplicateDeliveryAfterDatabaseReopen() {
        val file=File(directory.root,"db"); val source=Source()
        EffectFixture(file).use { h ->
            val box=Outbox(h.store,h.effects,source) { false }; h.effects.start()
            box.send(message("a")); box.send(message("a").copy(text="Do not replace")); await(box.sent())
            assertEquals("a",source.sent.single().text)
        }
        EffectFixture(file).use { h ->
            val box=Outbox(h.store,h.effects,source) { false }; h.effects.start()
            box.send(message("a")); await(box.sent())
            assertEquals(1,source.sent.size); assertEquals("sent",box.status("a"))
        }
    }
    @Test fun rollbackRemovesBothReceiptAndEffect() = EffectFixture(File(directory.root,"db")).use { h ->
        val source=Source(); val box=Outbox(h.store,h.effects,source) { false }; h.effects.start()
        try { h.store.atomic { box.send(message("a")); error("rollback") } } catch (_: IllegalStateException) {}
        await(box.sent())
        assertNull(box.status("a")); assertFalse(h.effects.pending(EffectKind.reply)); assertTrue(source.sent.isEmpty())
    }
    @Test fun ignoredAndGoneTargetsSetPermanentDroppedReceipts() = EffectFixture(File(directory.root,"db")).use { h ->
        val source=Source(); val box=Outbox(h.store,h.effects,source) { false }; h.effects.start()
        source.allowed.set(false); box.send(message("ignored")); await(box.sent())
        assertEquals("channelIgnored",h.store.receipts.get("ignored")!!.dropped!!.reason); assertTrue(source.sent.isEmpty())
        source.allowed.set(true); source.handler={ CompletableFuture.completedFuture(SendResult.gone) }
        box.send(message("gone")); await(box.sent())
        assertEquals("channelGone",h.store.receipts.get("gone")!!.dropped!!.reason)
        box.send(message("gone")); await(box.sent()); assertEquals(1,source.sent.size)
    }
    @Test fun withdrawalDoesNotLoseALateSuccessfulDelivery() = EffectFixture(File(directory.root,"db")).use { h ->
        val source=Source(); val hold=h.track(CompletableFuture<SendResult>()); val entered=CountDownLatch(1)
        source.handler={ entered.countDown(); hold }
        val box=Outbox(h.store,h.effects,source) { false }; h.effects.start(); box.send(message("late"))
        assertTrue(entered.await(3,TimeUnit.SECONDS))
        box.withdraw("late"); assertNull(box.status("late"))
        try { hold.complete(SendResult.sent); await(box.sent()) }
        finally { hold.complete(SendResult.sent) }
        assertEquals("sent",box.status("late")); box.send(message("late")); await(box.sent()); assertEquals(1,source.sent.size)
    }
    @Test fun threeFailuresReleaseLaterMessagesOfTheSameConversation() = EffectFixture(File(directory.root,"db")).use { h ->
        val source=Source()
        source.handler={ if(it.id=="a") throw IllegalStateException("offline"); CompletableFuture.completedFuture(SendResult.sent) }
        val box=Outbox(h.store,h.effects,source) { false }
        h.store.atomic { box.send(message("a")); box.send(message("b")); box.send(message("other","elsewhere")) }
        h.effects.start(); await(box.sent())
        assertEquals("pending",box.status("b")); assertEquals("sent",box.status("other"))
        h.clock.addAndGet(5000); await(box.sent()); assertEquals("pending",box.status("b"))
        h.clock.addAndGet(10000); await(box.sent())
        assertEquals(3L,h.row("reply","a").getValue("attempts")); assertEquals("sent",box.status("b"))
    }
    @Test fun sourceWaitingIsDeferredWithoutARecordedFailure() = EffectFixture(File(directory.root,"db")).use { h ->
        val source=Source().apply { handler={ CompletableFuture.completedFuture(SendResult.waiting) } }
        val box=Outbox(h.store,h.effects,source) { false }; h.effects.start(); box.send(message("a")); await(box.sent())
        assertEquals(0L,h.row("reply","a").getValue("attempts")); assertEquals("pending",box.status("a"))
        source.handler={ CompletableFuture.completedFuture(SendResult.sent) }; h.clock.addAndGet(5000); await(box.sent())
        assertEquals("sent",box.status("a"))
    }
    @Test fun sourceValidationRunsBeforeAnyReceiptIsCommitted() = EffectFixture(File(directory.root,"db")).use { h ->
        val source=Source().apply { validate={ error("Invalid source message") } }
        val box=Outbox(h.store,h.effects,source) { false }; h.effects.start()
        try { box.send(message("bad")); fail("Validation must fail") } catch (_: IllegalStateException) {}
        assertNull(box.status("bad")); assertFalse(h.effects.pending(EffectKind.reply))
    }
}
