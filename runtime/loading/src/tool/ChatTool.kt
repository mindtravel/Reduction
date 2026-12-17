package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ToolSpec

/** The host conveys a successful notification registration independently of model-visible text. */
data class CardOperationProof(val record: com.mindtravel.reduction.runtime.api.materials.CardLifecycleReceipt, val sourcePath: String)

data class ToolReceipt(val kind: String, val ref: String, val revision: String = "", val cardAction: CardOperationProof? = null,
                       val cardTitle: String? = null, val previousRevision: String? = null)

class ToolProblem(
    override val code: String,
    message: String,
    override val effect: com.mindtravel.reduction.runtime.api.model.ToolFailureEffect =
        com.mindtravel.reduction.runtime.api.model.ToolFailureEffect.fromCode(code),
    override val problem: com.mindtravel.reduction.runtime.api.model.ToolFailureCause? = null
) : IllegalStateException(message), com.mindtravel.reduction.runtime.api.model.ToolFailureProblem

data class ToolExecution(
    val text: String,
    val awaitingNotification: Boolean = false,
    val notificationProject: String? = null,
    val status: Status = Status.SUCCEEDED,
    val receipts: List<ToolReceipt> = emptyList(),
    val errorCode: String? = null,
    /** Pictures that belong to this answer, returned as part of the tool result itself. */
    val pictures: List<ChatImage> = emptyList(),
    /** A host-owned terminal answer. The model loop stops after the current tool batch. */
    val completion: String? = null
) {
    enum class Status { SUCCEEDED, FAILED }

    init {
        require(!awaitingNotification || (status == Status.SUCCEEDED && !notificationProject.isNullOrBlank()))
        require(completion == null || status == Status.SUCCEEDED) { "Only a successful tool can complete a turn" }
    }
}

interface ChatTool : CapabilityDeclaring {
    val spec: ToolSpec
    fun execute(argumentsJson: String): String
    fun executeWithOutcome(argumentsJson: String): ToolExecution = ToolExecution(execute(argumentsJson))

    /**
     * Pictures that belong to the answer [execute] has just given, for the assistant to look at.
     * A tool's answer is words; what it has to show follows it at once, in the same reply.
     * Asked for once after each call, on the thread that made the call.
     */
    fun pictures(): List<ChatImage> = emptyList()

    /** What this call does, in a few words, when the assistant did not say so itself. */
    fun describe(argumentsJson: String): String = spec.name
}
