package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import com.mindtravel.reduction.plugin.harness.superagent.core.liveTicket
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ticketCardState
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.triggerMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.triggerPreview
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Everything the beta harness needs beyond the shared desktop host: the master prompt, the turn
 * to original-message hand-off the host already makes, and the one conversation relay.
 */
internal class BetaConversationHost(
    private val conversation: () -> Conversation,
    /** The host recorder; a picture turn that falls back to text leaves a record here. */
    private val diagnostics: com.mindtravel.reduction.logging.diagnostics.DiagnosticLog? = null,
) {
    val relay = BetaConversationRelay(conversation)

    fun engine(turnTimeoutMs: Long = BetaConversationEngine.DEFAULT_TURN_TIMEOUT_MS,
               open: () -> BetaConversationRuntime) =
        BetaConversationEngine(relay = relay, turnTimeoutMs = turnTimeoutMs, diagnostics = diagnostics, open = open)
}

/** The beta master's own draft prompt; it names only the six tools the shelf leaves visible. */
internal fun betaMasterPrompt(): String = ModelText.text("harness/superagent-beta/master")

/** The same identities AssistantIngress.submit uses, so the engine treats the message as one event. */
internal fun betaUserTrigger(runtime: WorkspaceRuntime, origin: DispatchOrigin, text: String): Trigger {
    val reference = AssistantMessageRef(requireNotNull(origin.libraryId) { "Original library identity is missing" },
        requireNotNull(origin.conversationId) { "Original conversation identity is missing" }, origin.messageId)
    val workspace = runtime.config.workspace
    return Trigger(
        id = AssistantIngress.triggerId(reference), source = AssistantIngress.SOURCE,
        threads = listOf(AssistantIngress.thread(reference)),
        actor = ActorRef(AssistantIngress.SOURCE, "person"), human = true, addressed = "direct",
        at = instantTime(Instant.ofEpochMilli(origin.at)), text = text,
        // No channel: a beta ticket must never post through the old assistant result/ack channel.
        // The saved message's originals travel in the same manifest AssistantIngress writes, so the
        // workspace source freezes exactly the files the person attached to this message.
        meta = linkedMapOf(
            "libraryId" to reference.libraryId, "conversationId" to reference.conversationId,
            "originMessageId" to reference.messageId, "workspaceId" to workspace.id,
            "workspaceBinding" to workspace.bindingId,
            "attachments" to origin.attachments.map { file -> linkedMapOf(
                "id" to file.id, "name" to file.name, "mediaType" to file.mediaType, "sha256" to file.sha256
            ) },
        ),
    )
}

/** Names only: the master tells the worker where the files are, not what they contain. */
internal fun betaAttachmentNames(trigger: Trigger): List<String> =
    (trigger.meta["attachments"] as? List<*>).orEmpty().mapNotNull { item ->
        (item as? Map<*, *>)?.get("name") as? String
    }

/** Every unfinished ticket's stable facts, so the master decides new work versus a follow-up itself. */
internal fun betaOpenTickets(runtime: WorkspaceRuntime): List<Ticket> =
    runtime.store.tickets.list().filter(::liveTicket).sortedBy { it.createdAt }

private fun ticketFact(ticket: Ticket, source: Trigger?): JSONObject =
    JSONObject().put("ticket_id", ticket.id).put("title", ticket.title)
        .put("state", ticketCardState(ticket)).put("started_at", ticket.createdAt)
        .also { fact -> source?.let {
            fact.put("source_trigger_id", it.id).put("source_message", triggerPreview(it.text))
        } }

/** One card-shaped prompt: the message, the open tickets it may attach to, and the workspaces it may name. */
internal fun betaPrompt(trigger: Trigger, openTickets: List<Ticket>, workspaces: List<JSONObject> = emptyList(),
                        progress: (String) -> JSONObject? = { null },
                        source: (String) -> Trigger? = { null }): String {
    val value = triggerMessage(trigger).put("kind", "message")
    val attachments = betaAttachmentNames(trigger)
    if (attachments.isNotEmpty()) value.put("attachments", JSONArray(attachments))
    value.put("open_tickets", JSONArray(openTickets.map { ticket ->
        ticketFact(ticket, source(ticket.origin.triggerId)).also { fact ->
            if (fact.getString("state") == "working") fact.put("progress", progress(workerSessionId(ticket.id)))
        }
    }))
    value.put("workspaces", JSONArray(workspaces))
    return jsonText(value)
}
