/* Kotlin port of pinned SuperAgent app/resources.ts and app/cache.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.harness.superagent.core.Decision
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.UserError
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.latestReport
import com.mindtravel.reduction.plugin.harness.superagent.core.reached
import com.mindtravel.reduction.plugin.harness.superagent.core.record
import com.mindtravel.reduction.plugin.harness.superagent.core.runningAssignment
import com.mindtravel.reduction.plugin.harness.superagent.core.said
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.inputMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.triggerMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyJson
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executor

data class ResourceDescriptor(val name:String,val holds:String,val executor:Boolean=false)
val RESOURCE_DESCRIPTORS:List<ResourceDescriptor> = listOf(
    ResourceDescriptor("tickets","ticket cards, newest first; a card's state is person/review after a ready report, person/blocked or person/failed after those reports, person/answer with a question, person/delivery when an input could not reach the worker, working or working/queued while it works, idle once the worker ended its turn without a report, else how the ticket ended"),
    ResourceDescriptor("triggers","trigger cards with where each went, newest first"),
    ResourceDescriptor("threads","subscribed threads, newest activity first, with their labels, tickets, current assessment and polling errors"),
    ResourceDescriptor("thread/<key>","one thread: its label and link, its tickets and latest decisions, and its triggers, newest first",true),
    ResourceDescriptor("decisions","decisions, newest first"),
    ResourceDescriptor("decision/<id>","one decision with its audit"),
    ResourceDescriptor("ticket/<id>","a ticket's card, the trigger, decision and threads it is tied to, its latest assignments with the start of each report, and its inputs, newest first",true),
    ResourceDescriptor("ticket/<id>/assignment","its assignment text",true),
    ResourceDescriptor("ticket/<id>/assignments","its assignments, newest first, with the start of each report",true),
    ResourceDescriptor("ticket/<id>/inputs","its inputs, newest first",true),
    ResourceDescriptor("ticket/<id>/result","its latest report",true),
    ResourceDescriptor("ticket/<id>/report/<id>","the report of one of its assignments",true),
    ResourceDescriptor("ticket/<id>/transcript","its Executor Session's messages, newest first",true),
    ResourceDescriptor("ticket/<id>/message/<n>","one message of that transcript",true),
    ResourceDescriptor("ticket/<id>/input/<id>","one input it was delivered",true),
    ResourceDescriptor("trigger/<id>","a trigger's text, where it went, the message it replies to and the messages around it on its thread",true),
    ResourceDescriptor("settings","settings by block, each with the revision a save names: the small blocks whole, the Policy and the Source instances summarized"),
    ResourceDescriptor("settings/<block>","one settings block whole, as orchestrator_settings_save takes it: policy, eval, executor, pause or source:<id>"),
    ResourceDescriptor("prompts","the prompt revision each Session reads, the skills, and the saved versions"),
    ResourceDescriptor("prompts/<revision>","one prompt version by number, or current, the one the Session works under",true),
    ResourceDescriptor("prompts/defaults","the built-in prompt configuration, and the built-in parts by the key an override names"),
    ResourceDescriptor("prompt-preview/<id>","a composed prompt that orchestrator_prompts_save previewed"),
    ResourceDescriptor("models","model providers, the DSH default and each role's model"),
    ResourceDescriptor("models/<provider>","one provider's models"),
    ResourceDescriptor("feishu/<trigger-id>/…","a Feishu original, as the dsh-superagent-feishu skill describes",true),
    ResourceDescriptor("github/…","a GitHub original, as the dsh-superagent-github skill describes",true)
)
fun resourceGrammar(executor:Boolean):String = RESOURCE_DESCRIPTORS.filter{!executor||it.executor}.joinToString("; "){it.name+": "+it.holds}

/** Upstream LRU in UTF-16 code units: always retains the newest entry even if it exceeds the limit. */
class RuntimeTextCache(private val limit: Long) {
    private val texts = linkedMapOf<String, String>()
    private var size = 0L
    @Synchronized fun get(key: String): String? = texts.remove(key)?.also { texts[key] = it }
    @Synchronized fun set(key: String, text: String) {
        size -= texts.remove(key)?.length ?: 0
        texts[key] = text; size += text.length
        val entries = texts.entries.iterator()
        while (entries.hasNext()) {
            val item = entries.next()
            if (size <= limit || item.key == key) break
            size -= item.value.length; entries.remove()
        }
    }
    @Synchronized fun entries(): List<Pair<String, String>> = texts.entries.map { it.key to it.value }
}
data class ResourceSessionRevision(val sessionId: String, val revision: Long)
data class ResourcePromptStatus(val revision: Long, val notificationPending: Boolean, val sessions: List<ResourceSessionRevision>)
data class ResourceModelProvider(val id: String, val name: String, val models: List<NativeData>)
data class ResourceModelCatalog(val default: NativeData?, val groups: List<ResourceModelProvider>, val failures: List<NativeData>)
data class ResourceFeishuRef(val triggerId: String, val chatId: String, val messageId: String, val at: String)

/**
 * Core reads come from the actual workspace stores. External account reads, the
 * model catalogue and live session revisions are mandatory host facts, never
 * fake successful defaults. All entry and post-I/O checks run on workspace control.
 */
interface RuntimeResourceHost {
    val store: Store
    val inbox: SessionInbox
    val prompts: RuntimePrompts
    val settings: RuntimeSettings?
    val pages: RuntimeTextCache
    val masterId: String
    val control: Executor
    fun checkRead(sessionId: String, ticketId: String?, signal: CancelSignal)
    fun promptVersion(sessionId: String): PromptVersion
    fun mayRead(sessionId: String, revision: Long): Boolean
    fun promptStatus(): ResourcePromptStatus
    fun modelRetry(sessionId: String?): NativeData
    fun modelCatalog(signal: CancelSignal): CompletionStage<ResourceModelCatalog>
    fun sourceInstalled(source: String): Boolean
    fun feishuPageSize(): Int
    fun sourceLink(trigger: Trigger, signal: CancelSignal): CompletionStage<Map<String, String>>
    fun readGithub(resource: String, signal: CancelSignal): CompletionStage<Any?>
    fun readFeishu(ref: ResourceFeishuRef, resource: String, pageSize: Int, signal: CancelSignal): CompletionStage<Any?>
}

internal const val MAX_RESOURCE_PAGE_CHARS = 8000

class RuntimeResources(private val host: RuntimeResourceHost) {
    private data class Read(val resource: String, val offset: Long, val limit: Int?, val ticketId: String?, val sessionId: String, val signal: CancelSignal)
    fun read(resource: String, offset: Long = 0, limit: Int? = null, ticketId: String? = null,
             signal: CancelSignal = CancelSignal()): CompletionStage<Any?> {
        val result = CompletableFuture<Any?>()
        try { host.control.execute { try {
            require(offset >= 0) { "Resource offset must not be negative" }
            require(limit == null || limit in 1..MAX_RESOURCE_PAGE_CHARS) { "Resource limit must be between 1 and $MAX_RESOURCE_PAGE_CHARS" }
            val name = when {
                resource.startsWith("event/") -> "trigger/" + resource.removePrefix("event/")
                resource.startsWith("task/") -> "ticket/" + resource.removePrefix("task/")
                resource.startsWith("observation/") -> "decision/" + resource.removePrefix("observation/")
                else -> resource
            }
            val request = Read(name, offset, limit, ticketId, ticketId?.let(::workerSessionId) ?: host.masterId, signal)
            check(request)
            route(request).whenComplete { value, error -> if (error == null) result.complete(value) else result.completeExceptionally(error) }
        } catch (error: Throwable) { result.completeExceptionally(error) } } }
        catch (error: Throwable) { result.completeExceptionally(error) }
        return result
    }
    private fun check(read: Read) { read.signal.ensureActive(); host.checkRead(read.sessionId, read.ticketId, read.signal) }
    private fun main(read: Read): RuntimeSettings {
        check(read.ticketId == null && host.settings != null) { "This resource belongs to the main Session" }
        return host.settings!!
    }
    private fun text(read: Read, body: String): JSONObject = textPage(read.resource, body, read.offset, read.limit ?: 4000)
    private fun json(value: Any?) = PolicyJson.stringify(value)
    private fun immediate(value: Any?): CompletionStage<Any?> = CompletableFuture.completedFuture(value)
    private fun <T> after(read: Read, work: CompletionStage<T>, map: (T) -> Any?): CompletionStage<Any?> =
        work.thenApplyAsync({ value -> check(read); map(value) }, host.control)
    private fun <T> list(read: Read, fetch: (Long, Int) -> List<T>): JSONObject {
        val size = minOf(read.limit ?: 20, 50)
        val items = fetch(read.offset, size + 1)
        return JSONObject().put("items", JSONArray(items.take(size)))
            .put("next_offset", if (items.size > size) read.offset + size else JSONObject.NULL)
    }
    private fun <T> slice(items: List<T>, offset: Long, count: Int): List<T> {
        val first = minOf(offset, items.size.toLong()).toInt()
        return items.subList(first, first + minOf(count, items.size - first))
    }
    private fun readable(ticket: Ticket, trigger: Trigger) = reached(ticket, trigger, host.store.threads::get) ||
        trigger.id in ticket.origin.triggerIds || trigger.threads.any { ref -> ticket.follows.orEmpty().any { it.thread == threadKey(ref) } }
    private fun trigger(id: String, ticketId: String?): Trigger {
        val found = host.store.triggers.get(id) ?: throw UserError("unknownTrigger")
        if (ticketId != null) {
            val ticket = host.store.tickets.get(ticketId)
            if (ticket == null || !readable(ticket, found)) throw UserError("notReached")
        }
        return found
    }
    private fun ticket(id: String, own: String?): Ticket {
        check(own == null || own == id) { "Ticket does not belong to this worker" }
        return host.store.tickets.get(id) ?: throw UserError("unknownTicket")
    }
    private fun installed(source: String) { check(host.sourceInstalled(source)) { "Source is not installed: " + source } }
    private fun sourcePage(read: Read, source: String, authorize: () -> Unit, fetch: () -> CompletionStage<Any?>): CompletionStage<Any?> {
        installed(source); authorize()
        val key = read.sessionId + ":" + read.resource
        if (read.offset != 0L) {
            val body = host.pages.get(key) ?: error("Read this " + if (source == "feishu") "Feishu resource from offset 0 first" else "GitHub resource from offset 0 first")
            return immediate(text(read, body))
        }
        return after(read, fetch()) { value ->
            installed(source); authorize()
            val body = json(value); host.pages.set(key, body); text(read, body)
        }
    }
    private fun route(read: Read): CompletionStage<Any?> {
        val store = host.store; val name = read.resource
        return when {
            name == "tickets" -> { main(read); immediate(list(read) { offset, count -> slice(store.tickets.list(), offset, count).map { item ->
                mergeJson(ticketCard(item), JSONObject(host.modelRetry(if (runningAssignment(item) != null) workerSessionId(item.id) else null)))
            } }) }
            name == "triggers" -> { main(read); immediate(list(read) { offset, count ->
                store.values("SELECT value FROM trigger ORDER BY rowid DESC LIMIT ? OFFSET ?", count, offset).map(Trigger::fromJson)
                    .map { resourceTriggerCard(it, store.triggers.disposition(it.id)) }
            }) }
            name == "threads" -> { main(read); val threads = store.read.subscribedThreads().sortedByDescending { it.lastAt ?: it.createdAt }
                immediate(list(read) { offset, count -> slice(threads, offset, count).map { threadCard(it, resourceThreadTitle(store, it)) } }) }
            name.startsWith("thread/") -> thread(read, name.removePrefix("thread/"))
            name == "decisions" -> { main(read); immediate(list(read) { offset, count ->
                store.values("SELECT value FROM decision ORDER BY rowid DESC LIMIT ? OFFSET ?", count, offset).map(Decision::fromJson).map(::decisionCard)
            }) }
            name.startsWith("decision/") -> { main(read); immediate(decisionDetails(store.decisions.get(name.removePrefix("decision/")) ?: error("Unknown decision"))) }
            name == "settings" -> immediate(main(read).view())
            name.startsWith("settings/") -> immediate(text(read, json(main(read).block(name.removePrefix("settings/")))))
            name == "prompts" -> promptList(read)
            name.startsWith("prompts/") -> prompt(read, name.removePrefix("prompts/"))
            name.startsWith("prompt-preview/") -> {
                main(read); immediate(text(read, host.pages.get(read.sessionId + ":" + name) ?: error("Unknown preview for this Session")))
            }
            name == "models" -> {
                main(read); after(read, host.modelCatalog(read.signal)) { catalog ->
                    val settings = store.settings()
                    JSONObject().put("default", catalog.default?.let(::JSONObject) ?: JSONObject.NULL)
                        .put("roles", JSONObject().put("orchestrator", settings.eval.model?.toValue()?.let(::JSONObject) ?: JSONObject.NULL)
                            .put("worker", settings.executor.model?.toValue()?.let(::JSONObject) ?: JSONObject.NULL))
                        .put("failures", JSONArray(catalog.failures.map(::JSONObject)))
                        .put("providers", JSONArray(catalog.groups.map { JSONObject().put("id", it.id).put("name", it.name)
                            .put("count", it.models.size).put("read", "models/" + it.id) }))
                }
            }
            name.startsWith("models/") -> {
                main(read); after(read, host.modelCatalog(read.signal)) { catalog ->
                    val models = catalog.groups.find { it.id == name.removePrefix("models/") }?.models ?: error("Unknown model provider")
                    list(read) { offset, count -> slice(models, offset, count).map(::JSONObject) }
                }
            }
            name.startsWith("feishu/") -> {
                val id = name.removePrefix("feishu/").substringBefore('/')
                val found = trigger(id, read.ticketId)
                val ref = feishuRef(found) ?: error("A Feishu source trigger is required")
                sourcePage(read, "feishu", { trigger(id, read.ticketId) }) { host.readFeishu(ref, name, host.feishuPageSize(), read.signal) }
            }
            name.startsWith("github/") -> sourcePage(read, "github", {}) { host.readGithub(name, read.signal) }
            name.startsWith("trigger/") -> triggerResource(read, name.removePrefix("trigger/"))
            name.startsWith("ticket/") -> ticketResource(read, name.removePrefix("ticket/"))
            else -> error("Unknown context resource")
        }
    }
    private fun thread(read: Read, key: String): CompletionStage<Any?> {
        val store = host.store
        val thread = store.threads.get(key)
        val ticket = read.ticketId?.let(store.tickets::get)
        check(thread != null && (read.ticketId == null || read.ticketId in thread.subscriptions || ticket?.follows.orEmpty().any { it.thread == key })) {
            "Unknown or inaccessible thread"
        }
        val card = threadCard(thread, resourceThreadTitle(store, thread)); card.remove("read"); card.remove("tickets")
        val page = list(read) { offset, count -> store.values(
            "SELECT t.value FROM trigger_thread x JOIN trigger t ON t.id=x.id WHERE x.thread=? ORDER BY x.at DESC,t.rowid DESC LIMIT ? OFFSET ?",
            key, count, offset).map(Trigger::fromJson).map(::triggerLine) }
        if (read.ticketId == null) {
            card.put("tickets", JSONArray(thread.subscriptions.mapNotNull(store.tickets::get).map(::ticketCard)))
                .put("decisions", JSONArray(store.decisions.byThread(key).takeLast(5).asReversed().map(::decisionCard)))
        }
        return immediate(mergeJson(card, page))
    }
    private fun promptList(read: Read): CompletionStage<Any?> {
        main(read)
        val current = host.prompts.current(); val status = host.promptStatus()
        val history = host.prompts.history(read.offset, minOf(read.limit ?: 20, 50))
        val skills = host.prompts.skills(current.config).map { it.first }
        val changes = host.prompts.defaultChanged(current.config)
        val value = JSONObject().put("revision", status.revision).put("read", "prompts/" + current.revision)
            .put("notification_pending", status.notificationPending)
            .put("sessions", JSONArray(status.sessions.map { JSONObject().put("session_id", it.sessionId).put("revision", it.revision) }))
            .put("skills", JSONObject().put("built_in", JSONArray(skills.filter { it !in current.config.skills }.map { SUPERAGENT_SKILL_PREFIX + it }))
                .put("team", JSONArray(current.config.skills.keys.map { SUPERAGENT_SKILL_PREFIX + it })))
            .put("items", JSONArray(history.revisions.map { summary -> summary.toJson().also {
                it.remove("previousRevision"); it.remove("savedAt")
                it.put("previous_revision", summary.version.previousRevision ?: JSONObject.NULL).put("saved_at", summary.version.savedAt)
            } })).put("next_offset", history.nextOffset ?: JSONObject.NULL)
        changes.filter { !it.removed }.map { it.part }.takeIf(List<String>::isNotEmpty)?.let { value.put("default_changed", JSONArray(it)) }
        changes.filter { it.removed }.map { it.part }.takeIf(List<String>::isNotEmpty)?.let { value.put("removed_parts", JSONArray(it)) }
        return immediate(value)
    }
    private fun prompt(read: Read, rest: String): CompletionStage<Any?> {
        val bound = host.promptVersion(read.sessionId)
        if (rest == "defaults" && read.ticketId == null) return immediate(text(read, json(linkedMapOf(
            "revision" to 0, "config" to defaultPrompts().toValue(), "parts" to builtInParts().mapValues { it.value.text }))))
        val version = when {
            rest == "current" -> bound
            Regex("^\\d+$").matches(rest) -> rest.toLongOrNull()?.let { revision ->
                if (revision == 0L && host.prompts.current().revision == 0L) host.prompts.current()
                else try { host.prompts.version(revision) } catch (_: UserError) { null }
            }
            else -> null
        }
        check(version != null && (read.ticketId == null || host.mayRead(read.sessionId, version.revision))) { "Unknown or inaccessible prompt version" }
        return immediate(text(if (rest == "current") read.copy(resource = "prompts/" + version.revision) else read, json(version.toValue())))
    }
    private fun triggerResource(read: Read, id: String): CompletionStage<Any?> {
        check(id.isNotEmpty() && !id.contains('/')) { "Unknown context resource" }
        val store = host.store; val found = trigger(id, read.ticketId)
        return after(read, host.sourceLink(found, read.signal)) { link ->
            val current = trigger(id, read.ticketId)
            val ticket = read.ticketId?.let(store.tickets::get)
            fun shown(item: Trigger?) = item?.takeIf { ticket == null || readable(ticket, it) }
            val disposition = store.triggers.disposition(id)?.let { item ->
                if (ticket == null) item else item.copy(decisionId = null, fanout = item.fanout.filter { it == ticket.id }.toMutableList())
            }
            val value = resourceTriggerCard(current, disposition)
            value.remove("preview"); value.remove("chars"); value.remove("read")
            link.forEach { (name, body) -> value.put(name, body) }
            value.put("acknowledgement", store.receipts.get(key("ack", id))?.status ?: "not_requested")
            if (current.source == "assistant") value.put("source_details", assistantSourceDetails(current))
            feishuRef(current)?.let { ref -> value.put("context", JSONObject().put("skill", "dsh-superagent-feishu").also { refs ->
                listOf("message", "root", "parent", "thread", "around").forEach { refs.put(it, "feishu/" + ref.triggerId + "/" + it) }
            }) }
            if (read.offset == 0L) {
                val parent = if (current.source == "feishu") current.meta["parentId"] as? String else null
                shown(parent?.let { store.triggers.get(key("feishu", it)) })?.let { value.put("replied_to", triggerLine(it)) }
                val neighbours = store.read.neighbours(threadKey(current.threads.first()), current.at, current.id)
                value.put("around", JSONObject().also { around ->
                    shown(neighbours.before)?.let { around.put("before", triggerLine(it)) }
                    shown(neighbours.after)?.let { around.put("after", triggerLine(it)) }
                })
            }
            mergeJson(value, text(read, current.text))
        }
    }
    private fun ticketResource(read: Read, rest: String): CompletionStage<Any?> {
        val parts = rest.split('/')
        check(parts[0].isNotEmpty() && parts.size <= 3) { "Unknown context resource" }
        val id = parts[0]; val section = parts.getOrNull(1); val part = parts.getOrNull(2)
        val ticket = ticket(id, read.ticketId)
        if (section == null) {
            val bound = ticket.follows.orEmpty().map { it.thread }.toSet()
            val subscribed = host.store.read.subscribedThreads().filter { id in it.subscriptions }
            val threads = subscribed.map { TicketThread(it.key, it.context?.contains(id) == true, it.key in bound) } +
                bound.filter { key -> subscribed.none { it.key == key } }.map { TicketThread(it, bound = true) }
            val batch = ticket.origin.triggerIds.filter { it != ticket.origin.triggerId }.mapNotNull(host.store.triggers::get)
            val value = ticketDetails(ticket, threads, batch, read.ticketId != null)
            if (host.settings != null) mergeJson(value, JSONObject(host.modelRetry(if (runningAssignment(ticket) != null) workerSessionId(id) else null)))
            return immediate(value)
        }
        if (section == "assignments" || section == "inputs") {
            check(part == null) { "Unknown context resource" }
            val size = minOf(read.limit ?: if (section == "assignments") RESOURCE_ASSIGNMENTS else RESOURCE_INPUTS, 50)
            val page = if (section == "assignments") newestPage(ticket.assignments, read.offset, size, { assignmentLine(ticket, it) }, read.resource)
                else newestPage(ticket.inputs, read.offset, size, { inputLine(ticket, it, read.ticketId != null) }, read.resource)
            page.remove("next_resource"); if (!page.has("next_offset")) page.put("next_offset", JSONObject.NULL)
            return immediate(page)
        }
        if (section == "input" && !part.isNullOrEmpty()) {
            val input = ticket.inputs.find { key(it.id) == part || it.id == part } ?: error("Unknown ticket input")
            val trigger = if (input.kind == "trigger") input.triggerId?.let(host.store.triggers::get) else null
            if (trigger != null) return after(read, host.sourceLink(trigger, read.signal)) { link ->
                ticket(id, read.ticketId)
                text(read, inputMessage(input, triggerMessage(trigger, link, input.note)) ?: error("Unknown ticket input"))
            }
            return immediate(text(read, inputMessage(input) ?: error("Unknown ticket input")))
        }
        if (section == "message" && !part.isNullOrEmpty() && Regex("^\\d+$").matches(part)) {
            val index = part.toLongOrNull()
            val messages = transcript(id)
            val entry = index?.takeIf { it < messages.size }?.toInt()?.let { nativeTranscriptEntry(messages[it]) } ?: error("Unknown transcript entry")
            return immediate(text(read, json(entry)))
        }
        if (section == "report" && !part.isNullOrEmpty()) return immediate(text(read,
            ticket.assignments.find { it.id == part }?.report?.summary ?: error("Unknown assignment report")))
        check(part == null) { "Unknown context resource" }
        val body = when (section) {
            "assignment" -> ticket.execution?.assignment.orEmpty()
            "result" -> latestReport(ticket)?.summary.orEmpty()
            "transcript" -> transcript(id).mapIndexedNotNull { index, record ->
                nativeTranscriptEntry(record)?.let { entry ->
                    val blocks = entry.getJSONObject("message").getJSONArray("content")
                    val said = (0 until blocks.length()).joinToString(" ") { n -> blocks.getJSONObject(n).let {
                        if (it.optString("type") == "text") it.getString("text") else "[" + it.optString("type") + "]"
                    } }
                    json(JSONObject().put("type", entry.getString("type")).put("preview", preview(said).take(80))
                        .put("chars", json(entry).length).put("read", "ticket/" + id + "/message/" + index))
                }
            }.asReversed().joinToString("\n")
            else -> error("Unknown context resource")
        }
        return immediate(text(read, body))
    }
    private fun transcript(ticketId: String): List<SessionMessage> {
        val id = workerSessionId(ticketId)
        check(host.inbox.session(id) != null) { "Unknown worker Session" }
        return host.inbox.messages(id, SessionBox.history)
    }
    private fun triggerLine(trigger: Trigger): JSONObject = JSONObject().put("trigger_id", trigger.id).put("actor", trigger.actor.id)
        .put("human", trigger.human).put("at", trigger.at).put("preview", preview(trigger.text)).put("chars", trigger.text.length)
        .put("read", "trigger/" + trigger.id)
    private fun feishuRef(trigger: Trigger): ResourceFeishuRef? {
        if (trigger.source != "feishu") return null
        val chat = (trigger.meta["chatId"] as? String)?.takeIf(String::isNotEmpty) ?: return null
        val message = (trigger.meta["messageId"] as? String)?.takeIf(String::isNotEmpty) ?: return null
        return ResourceFeishuRef(trigger.id, chat, message, trigger.at)
    }
    /** Trusted Assistant ingress manifests only: never spread arbitrary trigger metadata. */
    private fun assistantSourceDetails(trigger: Trigger): JSONObject {
        val details = JSONObject()
        trigger.meta["originMessageId"]?.let {
            require(it is String && it.isNotBlank()) { "Invalid Assistant original message identity" }
            details.put("origin_message_id", it)
        }
        val raw = trigger.meta["attachments"] ?: emptyList<Any?>()
        require(raw is List<*>) { "Invalid Assistant original attachment manifest" }
        val attachments = raw.map { item ->
            require(item is Map<*, *>) { "Invalid Assistant original attachment" }
            val visible = JSONObject()
            for (field in listOf("id", "name", "mediaType", "sha256")) {
                val value = item[field]
                require(value is String && value.isNotBlank()) { "Invalid Assistant original attachment " + field }
                if (field == "sha256") require(Regex("^[a-fA-F0-9]{64}$").matches(value)) { "Invalid Assistant original digest" }
                visible.put(field, value)
            }
            visible
        }
        return details.put("attachments", JSONArray(attachments))
    }
}

/** Export native durable messages into the same visible event shape; reasoning is never a resource. */
internal fun nativeTranscriptEntry(record: SessionMessage): JSONObject? {
    val message = record.message(); val role = message.optString("role")
    val type = when (role) { "user" -> "user/message"; "assistant" -> "assistant/message"; "tool" -> "tool/result"; else -> return null }
    val content = JSONArray()
    when (val body = message.opt("content")) {
        is JSONArray -> (0 until body.length()).map(body::getJSONObject).forEach { if (it.optString("type") != "reasoning") content.put(it) }
        is String -> content.put(JSONObject().put("type", "text").put("text", body))
        null, JSONObject.NULL -> Unit
        else -> error("Invalid native transcript content")
    }
    message.optJSONArray("toolCalls")?.let { calls -> (0 until calls.length()).forEach { index ->
        val call = JSONObject(calls.getJSONObject(index).toString()).put("type", "tool-call"); content.put(call)
    } }
    message.optJSONArray("images")?.let { images -> (0 until images.length()).forEach { index ->
        content.put(JSONObject(images.getJSONObject(index).toString()).put("type", "image"))
    } }
    val visible = JSONObject().put("role", role).put("content", content)
    return transcriptEntry(JSONObject().put("type", type).put("data", if (role == "user") visible else JSONObject().put("message", visible)))
}
