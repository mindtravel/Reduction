package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.storage.SqliteDatabase
import com.mindtravel.reduction.runtime.api.workflow.ConversationDeliveryProtocol
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SendResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.ChannelLink
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceChannel
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

data class ConversationDeliveryScope(val workspaceId:String,val bindingId:String,val libraryId:String) {
    init { listOf(workspaceId,bindingId,libraryId).forEach { deliveryIdentity(it) } }
    internal fun value()=JSONObject().put("workspaceId",workspaceId).put("bindingId",bindingId).put("libraryId",libraryId)
}
/** Constructed only from the host-verified original and the authenticated originating device. */
data class ConversationDeliveryRoute(val reference:AssistantMessageRef,val originAt:Long,val targetSource:String,val turn:String,
                                     val thread:String=AssistantIngress.thread(reference).id) {
    init {
        require(reference.messageId.length in 1..256);require(originAt>0);deliverySource(targetSource)
        require(turn.length in 1..128);deliveryIdentity(turn);deliveryIdentity(thread)
    }
    internal fun value()=JSONObject().put("libraryId",reference.libraryId).put("conversationId",reference.conversationId)
        .put("originMessageId",reference.messageId).put("originAt",originAt).put("targetSource",targetSource).put("turn",turn)
        .put("thread",thread)
    companion object {
        internal fun read(value:JSONObject):ConversationDeliveryRoute {
            val reference=AssistantMessageRef(value.getString("libraryId"),
                value.getString("conversationId"),value.getString("originMessageId"))
            return ConversationDeliveryRoute(reference,value.getLong("originAt"),
                value.getString("targetSource"),value.getString("turn"),
                if (value.has("thread")) value.getString("thread") else AssistantIngress.legacyThread(reference).id)
        }
    }
}
sealed interface ConversationDeliveryReceipt {
    data class Saved(val displayed:String):ConversationDeliveryReceipt { init { require(displayed.isNotBlank()) } }
    data class Cleared(val clearedAt:Long):ConversationDeliveryReceipt { init { require(clearedAt>0) } }
    fun toJson():JSONObject=when(this) {
        is Saved->JSONObject().put("outcome","saved").put("displayed",displayed)
        is Cleared->JSONObject().put("outcome","cleared").put("clearedAt",clearedAt)
    }
    companion object {
        fun fromJson(value:JSONObject):ConversationDeliveryReceipt = when(value.opt("outcome")) {
            "saved"->{require(value.keySet()==setOf("outcome","displayed"));Saved(value.opt("displayed") as? String ?: error("Missing saved display text"))}
            "cleared"->{require(value.keySet()==setOf("outcome","clearedAt"))
                val raw=value.opt("clearedAt");require(raw is Number){"Clear cutoff must be an integer"}
                Cleared(BigDecimal(raw.toString()).longValueExact())}
            else->throw IllegalArgumentException("Unknown conversation delivery receipt")
        }
    }
}
sealed interface ConversationDeliveryAccess {
    data class Register(val route:ConversationDeliveryRoute):ConversationDeliveryAccess
    data class Send(val route:ConversationDeliveryRoute):ConversationDeliveryAccess
    /** A null route requests the bounded pending list for an already authenticated recipient. */
    data class Receive(val recipient:String,val route:ConversationDeliveryRoute?=null):ConversationDeliveryAccess
}
/** Read persisted delivery evidence independently when determining mirror eligibility. */
interface ConversationDeliveryReceiver {
    fun accept(event: JSONObject): Boolean
    fun receipt(event: JSONObject): JSONObject?
}
data class ConversationConfirmationPage(val processed:Int,val nextCursor:Long?)
interface ConversationDeliveryHost {
    val lifetime:CancelSignal
    /**
     * Validate current workspace binding, library and device/peer grants. Register
     * additionally re-reads the original user message. Invoke action exactly once
     * while authorization remains valid through its commit; no fake return value.
     */
    fun <T> authorized(scope:ConversationDeliveryScope,access:ConversationDeliveryAccess,action:()->T):T
    /** Queue eligibility. Called inside Core transactions: do not wait for runtime control. */
    fun fullReport(scope: ConversationDeliveryScope, message: OutboundMessage): JSONObject? = null
    fun channelAllowed(scope:ConversationDeliveryScope,route:ConversationDeliveryRoute):Boolean
    /**
     * Check the actual non-withdrawn Core outbound message and hold that check through
     * action (normally Store.atomic). Null means absent or no longer deliverable. No Hub lock
     * is held before this call; action must be invoked at most once.
     */
    fun <T:Any> withCurrentOutbound(message:OutboundMessage,action:()->T):T?
    /** The currently authorized paired counterpart, never a model-supplied device. */
    fun counterpart(scope:ConversationDeliveryScope,recipient:String):String?
    fun desktop(scope:ConversationDeliveryScope):ConversationDeliveryReceiver?
    /** Commit and read back the matching Core receipt; failure leaves the Hub confirmation replayable. */
    fun confirmed(message:OutboundMessage,result:SendResult):CompletionStage<Unit>
    /** Schedules the native delivery pump; must not block waiting for it. */
    fun wake(scope:ConversationDeliveryScope)
    fun observe(scope:ConversationDeliveryScope,type:String,value:JSONObject)
}

/**
 * Source messages and per-device delivery facts only. This dedicated database
 * contains no Ticket/Assignment state and never accesses a task-harness ledger.
 */
class SuperAgentConversationDelivery(
    val scope:ConversationDeliveryScope,private val database:SqliteDatabase,private val host:ConversationDeliveryHost,
    private val now:()->Long=System::currentTimeMillis
):SourceChannel,AutoCloseable {
    private data class Message(val id:String,val routeId:String,val route:ConversationDeliveryRoute,val outbound:OutboundMessage,
                               val assistantSummary:String?,val reportReference:JSONObject?)
    private data class Receipt(val displayed:String?,val clearedAt:Long?,val legacyAt:Long?) {
        fun terminal():SendResult?=if(displayed!=null)SendResult.sent else if(clearedAt!=null)SendResult.gone else null
    }
    private data class Offer(val event:JSONObject?=null,val terminal:SendResult?=null,val cancel:Boolean=false)
    private val monitor=Any()
    private val waits=linkedMapOf<String,MutableSet<CompletableFuture<SendResult>>>()
    private val confirmations=linkedMapOf<String,CompletableFuture<Unit>>()
    @Volatile private var closed=false
    private var cleanupDone=false
    private var closeAttempt:CompletableFuture<Throwable?>?=null
    private var closeOwner:Thread?=null
    private var lifetimeDetached=false
    private var waitsCancelled=false
    private var databaseClosed=false
    private val lifetimeRegistration:AutoCloseable
    init {
        try {
            database.transaction { sql->
                val tables=sql.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'").map{it.text(0)}
                require(tables.isEmpty()||"conversation_delivery_schema" in tables){"Not a conversation-delivery database"}
                if(tables.isNotEmpty()) {
                    val rows=sql.query("SELECT version,scope FROM conversation_delivery_schema")
                    require(rows.size==1&&rows[0].long(0)==1L&&JSONObject(rows[0].text(1)).similar(scope.value())){"Conversation-delivery schema or scope differs"}
                }else{
                    sql.execute("CREATE TABLE conversation_delivery_schema(version INTEGER NOT NULL,scope TEXT NOT NULL)")
                    sql.execute("INSERT INTO conversation_delivery_schema VALUES(1,?)",encode(scope.value()))
                }
                sql.execute("CREATE TABLE IF NOT EXISTS conversation_route(id TEXT PRIMARY KEY,value TEXT NOT NULL)")
                sql.execute("CREATE TABLE IF NOT EXISTS conversation_message(seq INTEGER PRIMARY KEY AUTOINCREMENT,id TEXT UNIQUE NOT NULL,core_id TEXT UNIQUE NOT NULL,route TEXT NOT NULL,value TEXT NOT NULL,offerable INTEGER NOT NULL DEFAULT 1)")
                sql.execute("CREATE TABLE IF NOT EXISTS conversation_offer(message TEXT NOT NULL,recipient TEXT NOT NULL,at INTEGER NOT NULL,PRIMARY KEY(message,recipient))")
                sql.execute("CREATE TABLE IF NOT EXISTS conversation_receipt(message TEXT NOT NULL,recipient TEXT NOT NULL,displayed TEXT,saved_at INTEGER,cleared_at INTEGER,legacy_at INTEGER,PRIMARY KEY(message,recipient))")
                sql.execute("CREATE TABLE IF NOT EXISTS conversation_clear(recipient TEXT PRIMARY KEY,cutoff INTEGER NOT NULL)")
                sql.execute("CREATE TABLE IF NOT EXISTS conversation_confirmation(seq INTEGER PRIMARY KEY AUTOINCREMENT,message TEXT UNIQUE NOT NULL,outcome TEXT NOT NULL,applied INTEGER NOT NULL DEFAULT 0)")
            }
        }catch(error:Throwable){runCatching{database.close()};throw error}
        lifetimeRegistration=host.lifetime.onCancel{cancelWaits(CancellationException("Delivery owner stopped before Source confirmation"))}
    }
    fun deliveryId(coreMessageId:String):String {
        deliveryIdentity(coreMessageId)
        return digest(ConversationDeliveryProtocol.PROTOCOL,scope.workspaceId,scope.bindingId,scope.libraryId,coreMessageId)
    }
    /** A retry may have a new transport turn; the first verified device/anchor stays immutable. */
    fun registerOriginal(route:ConversationDeliveryRoute):String {
        ensureOpen();host.lifetime.ensureActive();require(route.reference.libraryId==scope.libraryId)
        return authorized(ConversationDeliveryAccess.Register(route)) {
            val id=routeId(route.reference)
            database.transaction { sql->
                val saved=sql.query("SELECT value FROM conversation_route WHERE id=?",id).singleOrNull()?.let{JSONObject(it.text(0))}
                val old=saved?.let(ConversationDeliveryRoute::read)
                if(old==null)sql.execute("INSERT INTO conversation_route VALUES(?,?)",id,encode(route.value()))
                else {
                    // A route saved before topics existed has no thread of its own. Submitting that
                    // message again is the same registration, and its saved conversation topic stays.
                    val sameTopic=if(saved.has("thread")) route.thread==old.thread
                        else AssistantIngress.acceptsTopic(route.reference,route.thread)
                    require(sameTopic && old==route.copy(turn=old.turn,thread=old.thread)){"Original conversation route changed"}
                }
            }
            id
        }
    }
    override fun allowed(address:Map<String,String>,config:NativeData):Boolean = try {
        if(closed||host.lifetime.isCancelled)false else route(address)?.let{host.channelAllowed(scope,it)}==true
    }catch(_:Exception){false}
    fun originalRoute(address: Map<String, String>): ConversationDeliveryRoute? {
        ensureOpen()
        host.lifetime.ensureActive()
        return route(address)?.takeIf { host.channelAllowed(scope, it) }
    }
    /** Read the persisted route thread for an original message, including an answer's asking topic. */
    fun originalThread(reference: AssistantMessageRef): String? {
        ensureOpen()
        host.lifetime.ensureActive()
        require(reference.libraryId==scope.libraryId){"Source message belongs to another library"}
        return database.withSession{it.query("SELECT value FROM conversation_route WHERE id=?",routeId(reference)).singleOrNull()}
            ?.let{ConversationDeliveryRoute.read(JSONObject(it.text(0))).thread}
    }

    override fun link(address:Map<String,String>,links:Map<String,String>):ChannelLink {
        ensureOpen()
        val route=requireNotNull(route(address)){"Unknown original conversation"}
        check(host.channelAllowed(scope,route)){"Conversation route is not authorized"}
        return ChannelLink("",Localized("原对话","Original conversation"),AssistantIngress.triggerId(route.reference))
    }
    override fun send(message:OutboundMessage):CompletionStage<SendResult> = send(message,null)

    fun wasQueued(coreMessageId:String):Boolean = message(deliveryId(coreMessageId))!=null

    fun maySummarize(message:OutboundMessage):Boolean {
        ensureOpen();host.lifetime.ensureActive()
        val route=route(message.channel.address) ?: return false
        if(message.channel.source!=AssistantIngress.SOURCE || message.channel.thread!=route.thread)return false
        return authorized(ConversationDeliveryAccess.Send(route)) {
            host.channelAllowed(scope,route) && current(message) { true } == true
        }
    }

    fun send(message:OutboundMessage,assistantSummary:String?):CompletionStage<SendResult> {
        val future=CompletableFuture<SendResult>()
        try {
            ensureOpen();host.lifetime.ensureActive()
            require(message.channel.source==AssistantIngress.SOURCE&&message.text.isNotBlank()){"Invalid Assistant source message"}
            val route=requireNotNull(route(message.channel.address)){"Original conversation is not registered"}
            require(message.channel.thread==route.thread){"Source channel changed its original thread"}
            val id=deliveryId(message.id)
            // The assistant already said the hand-over aloud in its own words. Keep the
            // engine's acceptance acknowledgement out of the conversation, but still record
            // its delivery so the Core outbox and receipt settle instead of retrying.
            val acknowledged=message.kind==ACKNOWLEDGEMENT
            val terminal=authorized(ConversationDeliveryAccess.Send(route)) {
                check(host.channelAllowed(scope,route)){"Conversation route is not authorized"}
                val previous=message(id)
                if(previous!=null)require(same(previous.outbound,message)&&previous.route==route){"Source message ID was reused with different content or route"}
                confirmedOutcome(id) ?: run {
                    val admitted=current(message) {
                        val report = if (route.targetSource == DESKTOP) host.fullReport(scope,message) else null
                        val ref = report?.let { JSONObject().put("reference",it.getJSONObject("reference")).put("sha256",it.getString("sha256")) }
                        database.transaction { sql->
                            val value=message.toJson().putOpt("assistantSummary",assistantSummary?.takeIf(String::isNotBlank)).putOpt("reportReference",ref)
                            sql.execute("INSERT OR IGNORE INTO conversation_message(id,core_id,route,value) VALUES(?,?,?,?)",
                                id,message.id,routeId(route.reference),encode(value))
                            val stored=message(id)!!
                            require((stored.reportReference == null && ref == null) ||
                                (ref != null && stored.reportReference?.similar(ref) == true)) { "Result version or reference changed" }
                            require(same(stored.outbound,message)&&stored.route==route){"Source message ID was reused"}
                            sql.execute("UPDATE conversation_message SET offerable=? WHERE id=?",if(acknowledged)0 else 1,id)
                            if(acknowledged) {
                                sql.execute("INSERT OR IGNORE INTO conversation_confirmation(message,outcome) VALUES(?,?)",id,SendResult.sent.name)
                                val existing=sql.query("SELECT outcome FROM conversation_confirmation WHERE message=?",id).single().text(0)
                                check(existing==SendResult.sent.name){"An acknowledgement changed its delivered outcome"}
                            }else{
                                val cutoff=clearTime(route.targetSource)
                                if(cutoff>=route.originAt)writeReceipt(stored,route.targetSource,ConversationDeliveryReceipt.Cleared(cutoff),false)
                            }
                        }
                        true
                    }
                    if(admitted==null)throw CancellationException("Source message was withdrawn before delivery")
                    confirmedOutcome(id)
                }
            }
            if(terminal!=null){future.complete(terminal);confirm(id)}
            else {
                synchronized(monitor){check(!closed);waits.getOrPut(id){linkedSetOf()}.add(future)}
                future.whenComplete{_,_->synchronized(monitor){waits[id]?.let{set->set.remove(future);if(set.isEmpty())waits.remove(id)}}}
                if(host.lifetime.isCancelled)future.completeExceptionally(CancellationException("Delivery owner stopped"))
                else confirmedOutcome(id)?.let{complete(id,it)}
                emit("source.message.queued",JSONObject().put("deliveryId",id).put("sourceMessageId",message.id).put("targetSource",route.targetSource))
                host.wake(scope)
            }
        }catch(error:Throwable){future.completeExceptionally(error)}
        return future
    }
    /** Pending includes an offer fact, not a claim that a device saved or displayed the message. */
    fun pending(recipient:String):JSONArray {
        ensureOpen();host.lifetime.ensureActive();deliverySource(recipient)
        val cancelled=mutableListOf<String>()
        val completed=mutableListOf<Pair<String,SendResult>>()
        val output=authorized(ConversationDeliveryAccess.Receive(recipient)) {
            val counterpart=host.counterpart(scope,recipient)?.also(::deliverySource)
            val result=JSONArray();var after=0L
            while(result.length()<PAGE_SIZE) {
                val batch=database.withSession { sql->sql.query(
                    "SELECT seq,id FROM conversation_message m WHERE offerable=1 AND seq>? AND NOT EXISTS (SELECT 1 FROM conversation_receipt r WHERE r.message=m.id AND r.recipient=? AND (r.displayed IS NOT NULL OR r.cleared_at IS NOT NULL)) ORDER BY seq LIMIT 32",
                    after,recipient).map{it.long(0) to it.text(1)} }
                if(batch.isEmpty())break
                for((sequence,id) in batch) {
                    if(result.length()==PAGE_SIZE)break
                    after=sequence
                    val item=message(id)?:continue
                    val target=item.route.targetSource
                    if(target!=recipient&&target!=counterpart)continue
                    val offer=authorized(ConversationDeliveryAccess.Receive(recipient,item.route)){offer(item,recipient)}
                    offer.event?.let(result::put)
                    offer.terminal?.let{completed.add(id to it)}
                    if(offer.cancel)cancelled.add(id)
                }
            }
            host.lifetime.ensureActive();result
        }
        // Core Outbox continuations can take its SQL lock: never run them while
        // holding Hub SQL or a recipient/library authorization lock.
        cancelled.forEach{cancel(it,CancellationException("Source message was withdrawn before its primary offer"))}
        completed.forEach{(id,result)->complete(id,result);confirm(id)}
        return output
    }
    private fun offer(item:Message,recipient:String):Offer {
        host.lifetime.ensureActive()
        val id=item.id;val target=item.route.targetSource
        if(receipt(id,recipient)?.terminal()!=null)return Offer()
        var primary=receipt(id,target)
        if(target!=recipient&&target==DESKTOP) {
            if(primary?.displayed==null)return Offer()
            // Read current committed desktop history before producing a mirror.
            val receiver=host.desktop(scope)?:return Offer()
            val fresh=receiver.receipt(event(item,DESKTOP,null))?.let(ConversationDeliveryReceipt::fromJson)?:return Offer()
            when(fresh) {
                is ConversationDeliveryReceipt.Saved->check(fresh.displayed==primary.displayed){"Saved desktop display changed"}
                is ConversationDeliveryReceipt.Cleared->{writeReceipt(item,DESKTOP,fresh,false);primary=receipt(id,target)}
            }
        }
        val primaryClear=clearTime(target)
        if(primaryClear>=item.route.originAt) {
            database.transaction { sql->
                writeReceipt(item,target,ConversationDeliveryReceipt.Cleared(primaryClear),false)
                sql.execute("UPDATE conversation_message SET offerable=0 WHERE id=?",id)
            }
            return Offer(terminal=confirmedOutcome(id))
        }
        fun prepare():Offer {
            host.lifetime.ensureActive()
            val outboundEvent = event(item,recipient,receipt(id,target)?.displayed)
            return database.transaction { sql->
                val cleared=clearTime(recipient)
                if(cleared>=item.route.originAt) {
                    writeReceipt(item,recipient,ConversationDeliveryReceipt.Cleared(cleared),false)
                    Offer(terminal=confirmedOutcome(id))
                }else{
                    sql.execute("INSERT OR IGNORE INTO conversation_offer VALUES(?,?,?)",id,recipient,now())
                    Offer(event=outboundEvent)
                }
            }
        }
        // A confirmed primary delivery is a permanent fact even if Core withdrew
        // its pending row before the late ACK's continuation could recreate it.
        if(recipient!=target&&primary?.displayed!=null)return prepare()
        // The desktop already saved it, so the Source is settled; the phone that asked collects its copy when it next connects.
        if(confirmedOutcome(id)==SendResult.sent)return prepare()
        current(item.outbound){prepare()}?.let{return it}
        if(recipient!=target&&receipt(id,target)?.displayed!=null)return offer(item,recipient)
        database.transaction{it.execute("UPDATE conversation_message SET offerable=0 WHERE id=?",id)}
        return Offer(cancel=!offeredTo(id,target))
    }
    /**
     * Only an already-offered, currently authorized recipient may acknowledge.
     * A real late acknowledgement remains factual after Core withdrew its row.
     * A legacy id-only ACK is retained as weak evidence and never settles Source.
     */
    fun acknowledge(recipient:String,id:String,wire:JSONObject?):Boolean {
        ensureOpen();deliverySource(recipient);require(ID.matches(id)){"Invalid delivery ID"}
        val item=message(id)?:return false
        val proof=wire?.let(ConversationDeliveryReceipt::fromJson)
        var terminal:SendResult?=null
        val accepted=authorized(ConversationDeliveryAccess.Receive(recipient,item.route)) {
            val counterpart=host.counterpart(scope,recipient)
            if(item.route.targetSource!=recipient&&item.route.targetSource!=counterpart)return@authorized false
            if(!offeredTo(id,recipient))return@authorized false
            database.transaction {
                writeReceipt(item,recipient,proof,true)
                terminal=confirmedOutcome(id)
            }
            true
        }
        if(accepted){
            terminal?.let{complete(id,it);confirm(id)}
            emit(if(proof==null)"device.delivery.legacy_ack" else "device.delivery."+if(proof is ConversationDeliveryReceipt.Saved)"saved" else "cleared",
                JSONObject().put("deliveryId",id).put("recipientSource",recipient).put("primary",recipient==item.route.targetSource)
                    .put("proof",proof?.toJson()?:JSONObject.NULL))
        }
        return accepted
    }
    /** The desktop commit point uses the real Conversation and a real persisted history readback. */
    fun deliverDesktop():Int {
        val batch=pending(DESKTOP);var confirmed=0
        for(index in 0 until batch.length()) {
            val value=batch.getJSONObject(index)
            val item=message(value.getString("id"))?:continue
            val proof=authorized(ConversationDeliveryAccess.Receive(DESKTOP,item.route)) {
                val receiver=host.desktop(scope)?:return@authorized null
                val currentEvent = event(item, DESKTOP, value.optString("displayed").takeIf(String::isNotBlank))
                if (!receiver.accept(currentEvent)) return@authorized null
                receiver.receipt(currentEvent)?.also(ConversationDeliveryReceipt::fromJson)
            }?:break
            if(!acknowledge(DESKTOP,item.id,proof))break
            emit("device.delivery.desktop_receipt", JSONObject().put("deliveryId", item.id)
                .put("coreMessageId", item.outbound.id).put("originMessageId", item.route.reference.messageId)
                .put("originTurn", item.route.turn).putOpt("receiptOutcome", proof.optString("outcome"))
                .put("hasCaption", value.optJSONObject("fullReport")?.optString("caption")?.isNotBlank() == true ||
                    value.optString("assistantSummary").isNotBlank()))
            confirmed++
        }
        return confirmed
    }
    /**
     * Replays committed primary facts, including a late ACK after the old runtime
     * and its Outbox continuation ended. The cursor is confirmation insertion
     * order, so a late ACK for an old message cannot fall behind the cursor.
     */
    fun reconcileConfirmations(after:Long=0,limit:Int=32):CompletionStage<ConversationConfirmationPage> {
        require(after>=0&&limit in 1..100)
        val records=try {
            ensureOpen()
            database.withSession{sql->sql.query("SELECT seq,message FROM conversation_confirmation WHERE applied=0 AND seq>? ORDER BY seq LIMIT ?",after,limit+1)
                .map{it.long(0) to it.text(1)}}
        }catch(error:Throwable){return CompletableFuture.failedFuture(error)}
        val page=records.take(limit)
        var work:CompletionStage<Unit> = CompletableFuture.completedFuture(Unit)
        for((_,id) in page)work=work.thenCompose{confirm(id)}
        return work.thenApply{ConversationConfirmationPage(page.size,if(records.size>limit)page.last().first else null)}
    }
    /** Read-only transport facts for authorized native diagnostics, never Ticket state. */
    fun facts(recipient:String,id:String):JSONObject? {
        ensureOpen();deliverySource(recipient)
        val item=message(id)?:return null
        return authorized(ConversationDeliveryAccess.Receive(recipient,item.route)) {
            val value=receipt(id,recipient)
            JSONObject().put("deliveryId",id).put("sourceMessageId",item.outbound.id).put("targetSource",item.route.targetSource)
                .put("recipientSource",recipient).put("offered",offeredTo(id,recipient)).put("historySaved",value?.displayed!=null)
                .put("displayed",value?.displayed?:JSONObject.NULL).put("clearedAt",value?.clearedAt?:JSONObject.NULL)
                .put("legacyAcknowledged",value?.legacyAt!=null)
        }
    }
    private fun event(item:Message,recipient:String,displayed:String?):JSONObject = JSONObject()
        .put("protocol",PROTOCOL).put("id",item.id).put("sourceMessageId",item.outbound.id)
        .put("workspaceId",scope.workspaceId).put("workspaceBinding",scope.bindingId).put("project",scope.workspaceId)
        .put("libraryId",scope.libraryId).put("conversationId",item.route.reference.conversationId)
        .put("originMessageId",item.route.reference.messageId).put("originAt",item.route.originAt)
        .put("targetSource",item.route.targetSource).put("recipientSource",recipient).put("turn",item.route.turn)
        .put("summary",item.outbound.text).put("kind",item.outbound.kind).putOpt("assistantSummary",item.assistantSummary).also { value->
            if (item.reportReference != null && item.route.targetSource == DESKTOP && recipient == DESKTOP) {
                val report = requireNotNull(host.fullReport(scope,item.outbound)) { "Report reference is unavailable" }
                require(report.getJSONObject("reference").similar(item.reportReference.getJSONObject("reference")) &&
                    report.getString("sha256") == item.reportReference.getString("sha256")) { "Report version changed before delivery" }
                value.put("fullReport",JSONObject(report.toString()).put("caption",item.assistantSummary ?: report.getString("caption")))
            }
            item.outbound.ticketId?.let{value.put("ticket",it)}
            if(recipient!=item.route.targetSource){value.put("mirrored",true);displayed?.let{value.put("displayed",it)}}
        }
    private fun route(address:Map<String,String>):ConversationDeliveryRoute? {
        require(address.keys==setOf("libraryId","conversationId","originMessageId","originAt")){"Untrusted conversation routing fields"}
        val reference=AssistantMessageRef(address.getValue("libraryId"),address.getValue("conversationId"),address.getValue("originMessageId"))
        require(reference.libraryId==scope.libraryId){"Source message belongs to another library"}
        val at=address.getValue("originAt").toLong()
        require(at.toString()==address.getValue("originAt"))
        val found=database.withSession{it.query("SELECT value FROM conversation_route WHERE id=?",routeId(reference)).singleOrNull()}
            ?.let{ConversationDeliveryRoute.read(JSONObject(it.text(0)))}?:return null
        require(found.reference==reference&&found.originAt==at){"Original conversation anchor changed"}
        return found
    }
    private fun routeId(reference:AssistantMessageRef)=digest("superagent-conversation-route-v1",scope.workspaceId,scope.bindingId,
        scope.libraryId,reference.conversationId,reference.messageId)
    private fun message(id:String):Message?=database.withSession { sql->
        sql.query("SELECT m.route,r.value,m.value FROM conversation_message m JOIN conversation_route r ON r.id=m.route WHERE m.id=?",id).singleOrNull()?.let {
            val value=JSONObject(it.text(2))
            val outbound=OutboundMessage(value.getString("id"),ChannelRef.fromJson(value.getJSONObject("channel")),value.getString("text"),
                value.getString("kind"),if(value.has("ticketId")&&!value.isNull("ticketId"))value.getString("ticketId")else null)
            Message(id,it.text(0),ConversationDeliveryRoute.read(JSONObject(it.text(1))),outbound,
                value.optString("assistantSummary").takeIf(String::isNotBlank),value.optJSONObject("reportReference"))
        }
    }
    private fun receipt(id:String,recipient:String):Receipt?=database.withSession{
        it.query("SELECT displayed,cleared_at,legacy_at FROM conversation_receipt WHERE message=? AND recipient=?",id,recipient).singleOrNull()?.let { row->
            Receipt(row.nullableText(0)?.let{JSONObject(it).getString("text")},if(row.isNull(1))null else row.long(1),if(row.isNull(2))null else row.long(2))
        }
    }
    private fun confirmedOutcome(id:String):SendResult?=database.withSession{
        it.query("SELECT outcome FROM conversation_confirmation WHERE message=?",id).singleOrNull()?.let{row->SendResult.valueOf(row.text(0))}
    }
    private fun clearTime(recipient:String):Long=database.withSession{it.query("SELECT cutoff FROM conversation_clear WHERE recipient=?",recipient).singleOrNull()?.long(0)?:0L}
    private fun offeredTo(id:String,recipient:String)=database.withSession{it.query("SELECT 1 FROM conversation_offer WHERE message=? AND recipient=?",id,recipient).isNotEmpty()}
    private fun writeReceipt(item:Message,recipient:String,proof:ConversationDeliveryReceipt?,peer:Boolean) {
        database.transaction { sql->
            val previous=receipt(item.id,recipient)
            sql.execute("INSERT OR IGNORE INTO conversation_receipt(message,recipient) VALUES(?,?)",item.id,recipient)
            when(proof){
                is ConversationDeliveryReceipt.Saved->{
                    require(previous?.displayed==null||previous.displayed==proof.displayed){"Device changed a saved delivery receipt"}
                    if(previous?.clearedAt!=null) {
                        require(previous.displayed==proof.displayed){"A cleared delivery cannot be revived"}
                        return@transaction // A duplicate old saved proof does not undo its later clear.
                    }
                    sql.execute("UPDATE conversation_receipt SET displayed=?,saved_at=COALESCE(saved_at,?) WHERE message=? AND recipient=?",
                        encode(JSONObject().put("text",proof.displayed)),now(),item.id,recipient)
                }
                is ConversationDeliveryReceipt.Cleared->{
                    require(proof.clearedAt>=item.route.originAt){"Clear receipt does not cover the original message"}
                    sql.execute("UPDATE conversation_receipt SET cleared_at=MAX(COALESCE(cleared_at,0),?) WHERE message=? AND recipient=?",proof.clearedAt,item.id,recipient)
                    sql.execute("INSERT INTO conversation_clear VALUES(?,?) ON CONFLICT(recipient) DO UPDATE SET cutoff=MAX(cutoff,excluded.cutoff)",recipient,proof.clearedAt)
                }
                null->{require(peer);sql.execute("UPDATE conversation_receipt SET legacy_at=COALESCE(legacy_at,?) WHERE message=? AND recipient=?",now(),item.id,recipient)}
            }
            // The first device to save the reply settles the Source: the desktop is always here, a phone may be away for hours.
            // A clear only settles it when it comes from the device that asked.
            val settles=when(proof){
                is ConversationDeliveryReceipt.Saved->recipient==item.route.targetSource||recipient==DESKTOP
                is ConversationDeliveryReceipt.Cleared->recipient==item.route.targetSource
                null->false
            }
            if(settles) {
                val result=requireNotNull(receipt(item.id,recipient)?.terminal())
                sql.execute("INSERT OR IGNORE INTO conversation_confirmation(message,outcome) VALUES(?,?)",item.id,result.name)
            }
        }
    }
    private fun confirm(id:String):CompletableFuture<Unit> {
        val future=synchronized(monitor) {
            confirmations[id]?.let{return it}
            if(closed)return CompletableFuture.failedFuture(IllegalStateException("Delivery bridge is closed"))
            CompletableFuture<Unit>().also{confirmations[id]=it}
        }
        try {
            val row=database.withSession{it.query("SELECT outcome,applied FROM conversation_confirmation WHERE message=?",id).singleOrNull()}
            if(row==null||row.long(1)==1L)future.complete(Unit)
            else {
                val item=requireNotNull(message(id))
                val outcome=SendResult.valueOf(row.text(0));require(outcome!=SendResult.waiting)
                // Both calls and completions are outside Hub SQL and authorization locks.
                host.confirmed(item.outbound,outcome).whenComplete { _,failure->
                    if(failure!=null)future.completeExceptionally(failure)
                    else try {
                        ensureOpen()
                        database.transaction{it.execute("UPDATE conversation_confirmation SET applied=1 WHERE message=? AND outcome=?",id,outcome.name)}
                        future.complete(Unit)
                    }catch(error:Throwable){future.completeExceptionally(error)}
                }
            }
        }catch(error:Throwable){future.completeExceptionally(error)}
        future.whenComplete { _,failure->
            synchronized(monitor){if(confirmations[id]===future)confirmations.remove(id)}
            if(failure!=null)emit("source.confirmation.pending",JSONObject().put("deliveryId",id).put("error",failure.javaClass.simpleName))
        }
        return future
    }
    private fun <T> authorized(access:ConversationDeliveryAccess,action:()->T):T {
        var entered=false
        val value=host.authorized(scope,access){check(!entered){"Authorization action was invoked twice"};entered=true;ensureOpen();action()}
        check(entered){"Authorization returned without performing its action"}
        return value
    }
    private fun <T:Any> current(message:OutboundMessage,action:()->T):T? {
        var entered=false
        val value=host.withCurrentOutbound(message){check(!entered);entered=true;action()}
        check((value!=null)==entered){"Current-outbound proof did not perform its action"}
        return value
    }
    private fun same(first:OutboundMessage,second:OutboundMessage)=first==second
    private fun complete(id:String,result:SendResult) {
        val selected=synchronized(monitor){waits.remove(id)?.toList().orEmpty()}
        selected.forEach{it.complete(result)}
    }
    private fun cancel(id:String,error:Throwable) {
        val selected=synchronized(monitor){waits.remove(id)?.toList().orEmpty()}
        selected.forEach{it.completeExceptionally(error)}
    }
    private fun cancelWaits(error:Throwable) {
        val selected=synchronized(monitor){waits.values.flatMap{it.toList()}.also{waits.clear()}}
        selected.forEach{it.completeExceptionally(error)}
    }
    private fun ensureOpen(){check(!closed){"Conversation-delivery bridge is closed"}}
    private fun emit(type:String,value:JSONObject){runCatching{host.observe(scope,type,value)}}
    override fun close() {
        val (attempt,owner)=synchronized(monitor) {
            if(cleanupDone)return
            closed=true // Admission stops permanently, even when resource cleanup must be retried.
            closeAttempt?.let {
                check(closeOwner!==Thread.currentThread()){"Reentrant conversation-delivery cleanup"}
                return@synchronized it to false
            }
            CompletableFuture<Throwable?>().also{closeAttempt=it;closeOwner=Thread.currentThread()} to true
        }
        if(owner) {
            var failure:Throwable?=null
            fun step(action:()->Unit) {
                try{action()}catch(error:Throwable){
                    if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error)
                }
            }
            // A failing stage cannot strand the other owned resources or their callers.
            step{if(!lifetimeDetached){lifetimeRegistration.close();lifetimeDetached=true}}
            step{if(!waitsCancelled){cancelWaits(CancellationException("Conversation-delivery bridge closed"));waitsCancelled=true}}
            step{if(!databaseClosed){database.close();databaseClosed=true}}
            synchronized(monitor) {
                cleanupDone=failure==null
                closeOwner=null;closeAttempt=null
                // Keep the original exception (including its suppressed failures), even if
                // a stage itself threw CompletionException or CancellationException.
                attempt.complete(failure)
            }
        }
        attempt.join()?.let{throw it}
    }
    companion object {
        const val PROTOCOL=ConversationDeliveryProtocol.PROTOCOL
        const val DESKTOP=ConversationDeliveryProtocol.DESKTOP
        private const val ACKNOWLEDGEMENT="acknowledgement"
        const val PAGE_SIZE=8
        private val ID=Regex("^[0-9a-f]{64}$")
    }
}
private fun deliveryIdentity(value:String){require(value.isNotBlank()&&value.none(Char::isISOControl)){"Invalid delivery identity"}}
private fun deliverySource(value:String){
    if(value=="desktop")return
    require(value.startsWith("phone/")){"Unknown delivery recipient"}
    val id=value.removePrefix("phone/");require(UUID.fromString(id).toString()==id){"Invalid paired-device generation"}
}
private fun digest(vararg values:String)=MessageDigest.getInstance("SHA-256").digest(encode(JSONArray(values.toList())).toByteArray(Charsets.UTF_8))
    .joinToString(""){"%02x".format(it)}
/** Preserve numeric JSON spelling and escape only unpaired UTF-16 code units. */
private fun encode(value:Any):String {
    val raw=value.toString()
    return buildString {
        for(index in raw.indices) {
            val ch=raw[index]
            val unpaired=ch.isHighSurrogate()&&(index+1==raw.length||!raw[index+1].isLowSurrogate())||
                ch.isLowSurrogate()&&(index==0||!raw[index-1].isHighSurrogate())
            if(unpaired)append("\\u").append(ch.code.toString(16).padStart(4,'0'))else append(ch)
        }
    }
}
