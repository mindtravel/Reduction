package com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant

import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineForSources
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import java.time.Instant

// Public source identities now belong to runtime/api. These local names keep the
// in-progress SuperAgent adapter move mechanical; no domain type enters the public contract.
typealias AssistantWorkspaceRef = com.mindtravel.reduction.runtime.api.workflow.WorkspaceRef
typealias AssistantMessageRef = com.mindtravel.reduction.runtime.api.workflow.OriginalMessageRef
typealias AssistantMessageRole = com.mindtravel.reduction.runtime.api.workflow.SourceMessageRole
typealias AssistantOriginal = com.mindtravel.reduction.runtime.api.workflow.OriginalAttachment
typealias PersistedAssistantMessage = com.mindtravel.reduction.runtime.api.workflow.PersistedSourceMessage
typealias AssistantIngressHost = com.mindtravel.reduction.runtime.api.workflow.WorkspaceOriginalAccess

/** These are upstream receive outcomes, not acceptance or worker execution states. */
enum class AssistantReceiveResult { stored, duplicate, filtered }
data class AssistantIngressReceipt(
    val workspace: AssistantWorkspaceRef,
    val triggerId: String,
    val thread: ThreadRef,
    val received: AssistantReceiveResult
)

/** Converts one verified user event to one Trigger; all routing decisions stay in Engine. */
class AssistantIngress(
    val workspace: AssistantWorkspaceRef,
    host: AssistantIngressHost,
    private val receive: (Trigger) -> String
) {
    private val source = com.mindtravel.reduction.runtime.api.workflow.OriginalMessageVerifier(host)

    constructor(workspace: AssistantWorkspaceRef, host: AssistantIngressHost, engine: EngineForSources) :
        this(workspace, host, engine::receive)

    /**
     * [brief] is what the receiving workspace is asked to do, written by the sender. The saved
     * user message still decides identity (which turn this belongs to, where the result goes,
     * whether it was sent before) and is verified to exist; its words are not handed over.
     */
    fun submit(
        reference: AssistantMessageRef,
        brief: String,
        topic: ThreadRef = thread(reference),
        /**
         * The message attachments named for this hand-over. Null keeps every original, for the
         * legacy callers and the frozen snapshots they already stored; an empty set sends none.
         */
        selection: Set<String>? = null
    ): AssistantIngressReceipt {
        require(brief.isNotBlank()) { "A request needs a brief" }
        require(topic.source == SOURCE && topic.id.isNotBlank()) { "Invalid assistant topic" }
        return source.withAuthorizedMessage(workspace, reference) { original ->
            val at = instantTime(Instant.ofEpochMilli(original.atMillis))
            val named = if (selection == null) original.originals else {
                val kept = original.originals.filter { it.id in selection }
                require(kept.size == selection.size) { "Named attachment is not part of the original message" }
                kept
            }
            val trigger = Trigger(
                id = triggerId(reference), source = SOURCE, threads = listOf(topic),
                actor = ActorRef(SOURCE, original.actorId), human = true, addressed = "direct",
                at = at, text = brief,
                channel = ChannelRef(SOURCE, topic.id, linkedMapOf(
                    "libraryId" to reference.libraryId, "conversationId" to reference.conversationId,
                    "originMessageId" to reference.messageId, "originAt" to original.atMillis.toString()
                )),
                meta = linkedMapOf(
                    "libraryId" to reference.libraryId, "conversationId" to reference.conversationId,
                    "originMessageId" to reference.messageId,
                    "workspaceId" to workspace.id, "workspaceBinding" to workspace.bindingId,
                    "attachments" to named.map { file -> linkedMapOf(
                        "id" to file.id, "name" to file.name, "mediaType" to file.mediaType, "sha256" to file.sha256
                    ) }
                )
            )
            AssistantIngressReceipt(workspace, trigger.id, topic, AssistantReceiveResult.valueOf(receive(trigger)))
        }
    }

    companion object {
        const val SOURCE = "assistant"
        fun triggerId(reference: AssistantMessageRef): String = key("assistant-trigger", reference.libraryId, reference.messageId)
        fun thread(reference: AssistantMessageRef): ThreadRef = ThreadRef(SOURCE,
            key("assistant-thread", reference.libraryId, reference.conversationId, reference.messageId))
        fun legacyThread(reference: AssistantMessageRef): ThreadRef = ThreadRef(SOURCE,
            key("assistant-thread", reference.libraryId, reference.conversationId))
        fun acceptsTopic(reference: AssistantMessageRef, threadId: String): Boolean =
            threadId == thread(reference).id || threadId == legacyThread(reference).id
    }
}

