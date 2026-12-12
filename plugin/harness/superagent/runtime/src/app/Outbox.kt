/* Port of pinned SuperAgent app/outbox.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Outbox as OutboxPort
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

enum class SendResult { sent, gone, waiting }

/** The Source-specific part of delivery. Implementations send idempotently by message.id. */
interface ChannelDelivery {
    fun enabled(source: String): Boolean
    fun channelAllowed(channel: ChannelRef): Boolean
    fun send(message: OutboundMessage): CompletionStage<SendResult>
    fun validateOutgoing(message: OutboundMessage) {}
}

/** Receipts and reply effects are committed together; only the Source confirms delivery. */
class Outbox(private val store: Store, private val effects: Effects, private val sources: ChannelDelivery,
             private val paused: () -> Boolean) : OutboxPort {
    init {
        effects.handle(EffectKind.reply, EffectOptions(limit = { if (paused()) 0 else 1 },
            retryInitialMs = 5_000, retryMaximumMs = 300_000)) { _, id -> deliver(id) }
    }
    override fun send(message: OutboundMessage) {
        sources.validateOutgoing(message)
        store.atomic {
            if (store.receipts.add(message)) effects.enqueue(EffectKind.reply, message.id, JSONObject())
        }
    }
    override fun status(id: String) = store.receipts.get(id)?.status
    override fun withdraw(id: String) {
        store.atomic { if (store.receipts.withdraw(id)) effects.cancel(EffectKind.reply, id) }
    }
    fun sent(): CompletableFuture<Unit> = effects.idle(EffectKind.reply)
    private fun deliver(id: String): CompletionStage<Unit> {
        val receipt = store.receipts.get(id)
        if (receipt?.status != "pending") return CompletableFuture.completedFuture(Unit)
        val message = receipt.message
        if (!sources.enabled(message.channel.source)) throw Later("The Source is off or not installed")
        if (store.receipts.behind(id, FAILURES_BEFORE_ERROR)) throw Later("An earlier message of this ticket to this conversation waits")
        if (!sources.channelAllowed(message.channel)) {
            store.receipts.settle(message, "channelIgnored")
            return CompletableFuture.completedFuture(Unit)
        }
        return sources.send(message).thenApply { result ->
            if (result == SendResult.waiting) throw Later("The Source is not installed")
            store.receipts.settle(message, if (result == SendResult.gone) "channelGone" else "sent")
            Unit
        }
    }
}
