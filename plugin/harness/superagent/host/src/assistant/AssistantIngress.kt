package com.mindtravel.reduction.superagent.assistant

import com.mindtravel.reduction.superagent.core.ActorRef
import com.mindtravel.reduction.superagent.core.ChannelRef
import com.mindtravel.reduction.superagent.core.EngineForSources
import com.mindtravel.reduction.superagent.core.ThreadRef
import com.mindtravel.reduction.superagent.core.Trigger
import com.mindtravel.reduction.superagent.core.instantTime
import com.mindtravel.reduction.superagent.core.key
import java.time.Instant

// Public source identities now belong to runtime/api. These local names keep the
// in-progress SuperAgent adapter move mechanical; no domain type enters the public contract.
typealias AssistantWorkspaceRef = com.mindtravel.reduction.core.workflow.WorkspaceRef
typealias AssistantMessageRef = com.mindtravel.reduction.core.workflow.OriginalMessageRef
typealias AssistantMessageRole = com.mindtravel.reduction.core.workflow.SourceMessageRole
typealias AssistantOriginal = com.mindtravel.reduction.core.workflow.OriginalAttachment
typealias PersistedAssistantMessage = com.mindtravel.reduction.core.workflow.PersistedSourceMessage
typealias AssistantIngressHost = com.mindtravel.reduction.core.workflow.WorkspaceOriginalAccess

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
    private val source = com.mindtravel.reduction.core.workflow.OriginalMessageVerifier(host)

    constructor(workspace: AssistantWorkspaceRef, host: AssistantIngressHost, engine: EngineForSources) :
        this(workspace, host, engine::receive)

    fun submit(reference: AssistantMessageRef): AssistantIngressReceipt {
        return source.withAuthorizedMessage(workspace, reference) { original ->
            val at = instantTime(Instant.ofEpochMilli(original.atMillis))
            val thread = thread(reference)
            val trigger = Trigger(
                id = triggerId(reference), source = SOURCE, threads = listOf(thread),
                actor = ActorRef(SOURCE, original.actorId), human = true, addressed = "direct",
                at = at, text = original.text,
                channel = ChannelRef(SOURCE, thread.id, linkedMapOf(
                    "libraryId" to reference.libraryId, "conversationId" to reference.conversationId,
                    "originMessageId" to reference.messageId, "originAt" to original.atMillis.toString()
                )),
                meta = linkedMapOf(
                    "libraryId" to reference.libraryId, "conversationId" to reference.conversationId,
                    "originMessageId" to reference.messageId,
                    "workspaceId" to workspace.id, "workspaceBinding" to workspace.bindingId,
                    "attachments" to original.originals.map { file -> linkedMapOf(
                        "id" to file.id, "name" to file.name, "mediaType" to file.mediaType, "sha256" to file.sha256
                    ) }
                )
            )
            AssistantIngressReceipt(workspace, trigger.id, thread, AssistantReceiveResult.valueOf(receive(trigger)))
        }
    }

    companion object {
        const val SOURCE = "assistant"
        fun triggerId(reference: AssistantMessageRef): String = key("assistant-trigger", reference.libraryId, reference.messageId)
        fun thread(reference: AssistantMessageRef): ThreadRef = ThreadRef(SOURCE,
            key("assistant-thread", reference.libraryId, reference.conversationId))
    }
}

