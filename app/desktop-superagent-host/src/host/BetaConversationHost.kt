package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopTaskHarness
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ticketCard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.triggerMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.FolderTaskFacts
import com.mindtravel.reduction.runtime.api.workflow.TaskHarness
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAuthorization
import com.mindtravel.reduction.runtime.loading.tool.AssistantToolsBinding
import org.json.JSONArray
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Everything the beta harness needs beyond the shared desktop host: the master prompt, the turn
 * to original-message hand-off the host already makes, and the one conversation relay.
 */
internal class BetaConversationHost(
    private val conversation: () -> Conversation,
    private val masterPrompt: () -> String = ::betaMasterPrompt,
    /** The host recorder; a picture turn that falls back to text leaves a record here. */
    private val diagnostics: com.mindtravel.reduction.logging.diagnostics.DiagnosticLog? = null,
) {
    private val origins = ConcurrentHashMap<String, DispatchOrigin>()
    val relay = BetaConversationRelay(conversation)

    fun prompt(): String = masterPrompt()

    fun engine(turnTimeoutMs: Long = BetaConversationEngine.DEFAULT_TURN_TIMEOUT_MS,
               open: () -> BetaConversationRuntime) =
        BetaConversationEngine(originOf = origins::get, relay = relay, turnTimeoutMs = turnTimeoutMs,
            diagnostics = diagnostics, open = open)

    /**
     * Records the host's existing capabilities hand-off without adding a field to ChatRequest.
     * The beta master writes its own tools, so the old assistant workspace tools (send_request,
     * read_result, pending questions) are never handed to it: the binding is deliberately empty.
     */
    fun harness(base: DesktopTaskHarness): DesktopTaskHarness =
        object : DesktopTaskHarness, TaskHarness by base, FolderTaskFacts by base {
            override fun bindAssistant(origin: DispatchOrigin?, turn: String, access: AssistantWorkspaceAccess,
                                       target: String, notify: Boolean, authority: WorkspaceAuthorization?): AssistantToolsBinding {
                if (origin != null) origins[turn] = origin
                return AssistantToolsBinding(emptyList()) { it }
            }
        }
}

/** The beta master's own draft prompt; it names only the six tools the shelf leaves visible. */
internal fun betaMasterPrompt(): String = ModelText.text("harness/superagent-beta/master")

/** The same identities AssistantIngress.submit uses, so the engine treats the message as one event. */
internal fun betaUserTrigger(runtime: WorkspaceRuntime, origin: DispatchOrigin, text: String): Trigger {
    val reference = AssistantMessageRef(requireNotNull(origin.libraryId) { "Original library identity is missing" },
        requireNotNull(origin.conversationId) { "Original conversation identity is missing" }, origin.messageId)
    val threads = linkedSetOf(AssistantIngress.thread(reference))
    for (ticket in betaLiveTickets(runtime, reference)) {
        runtime.store.triggers.get(ticket.origin.triggerId)?.threads?.firstOrNull()?.let(threads::add)
    }
    val workspace = runtime.config.workspace
    return Trigger(
        id = AssistantIngress.triggerId(reference), source = AssistantIngress.SOURCE, threads = threads.toList(),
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

/** Tickets a follow-up reaches: live ones dispatched from this same conversation. */
internal fun betaLiveTickets(runtime: WorkspaceRuntime, reference: AssistantMessageRef): List<Ticket> =
    runtime.store.tickets.list().filter { ticket ->
        ticket.ended == null && runtime.store.triggers.get(ticket.origin.triggerId)?.let { trigger ->
            trigger.source == AssistantIngress.SOURCE &&
                trigger.meta["libraryId"] == reference.libraryId &&
                trigger.meta["conversationId"] == reference.conversationId
        } == true
    }

/** One card-shaped prompt: the message, and where the engine already delivered it. */
internal fun betaPrompt(trigger: Trigger, delivered: List<Ticket>): String {
    val value = triggerMessage(trigger).put("kind", "message")
    val attachments = betaAttachmentNames(trigger)
    if (attachments.isNotEmpty()) value.put("attachments", JSONArray(attachments))
    if (delivered.isNotEmpty()) value.put("delivered_to", JSONArray(delivered.map(::ticketCard)))
    return jsonText(value)
}
