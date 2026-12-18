package com.mindtravel.reduction.runtime.api.model

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import org.json.JSONArray

/** The host's output requirement, independent of a provider's wire-level tool selector. */
enum class ToolRequirement { AUTO, NONE, REQUIRED }
enum class ToolEnforcement { NONE, AUTO, NATIVE_REQUIRED, HOST_VALIDATED }

/** A decision for the configured model and mode. No setting is silently changed. */
data class ModelPlan(val enforcement: ToolEnforcement, val reason: String = "")

/** Public identity plus an opaque configuration fingerprint; it never contains a credential. */
data class ModelBinding(val provider: String, val model: String, val configuration: String)

/** Content types are independent of tool permissions and any speech conversion done by the host. */
enum class ModelContent { TEXT, IMAGE, AUDIO }

/** One inference. Credentials and endpoint configuration belong to the bound model session. */
data class ModelInput(
    val messages: List<ChatMessage>,
    val tools: List<ToolSpec>,
    val temperature: Double = 0.7,
    val requirement: ToolRequirement = ToolRequirement.AUTO,
    val cancellation: CancelSignal = CancelSignal(),
    val diagnostic: DiagnosticSpan? = null,
    val diagnosticSources: JSONArray = JSONArray(),
    val diagnosticRequestId: String? = null,
    val requiredOutput: ModelContent = ModelContent.TEXT
)

/** Only the owning adapter reads payload. Hosts preserve it without inspecting provider state. */
class ModelContinuation(val binding: ModelBinding, val payload: String) {
    override fun toString(): String = "ModelContinuation(binding=$binding,payload=[opaque])"
}

interface ModelSession : AutoCloseable {
    val binding: ModelBinding
    /** The owner may keep this session alive between separate model turns until the role releases it. */
    val reusableAcrossTurns: Boolean get() = false
    /**
     * The program behind this session does a worker's whole task with its own tools and cannot call
     * host tools. Its final message of a completed turn is the task's result, so the host reports it
     * on the worker's behalf instead of waiting for a report tool call that never comes.
     */
    val runsWholeTask: Boolean get() = false
    fun negotiate(input: ModelInput): ModelPlan
    fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit)
    fun importContinuation(value: ModelContinuation)
    fun exportContinuation(): ModelContinuation?
    override fun close()
}

enum class ModelFailureKind { UNSUPPORTED, INVALID_INPUT, INVALID_OUTPUT, MISSING_REQUIRED_TOOL, INCOMPLETE, PROVIDER_FAILURE, CONTINUATION_MISMATCH, CLEANUP_FAILED, CLOSED }

class ModelFailure private constructor(
    val kind: ModelFailureKind,
    message: String,
    cause: Throwable?,
    /** The provider confirmed completion and supplied neither visible content nor a tool call. */
    val completedWithoutOutput: Boolean,
    /** The tool name the model called although this request did not declare it. */
    val undeclaredTool: String? = null
) : ApiException(message, cause) {
    constructor(kind: ModelFailureKind, message: String, cause: Throwable? = null) : this(kind, message, cause, false)

    companion object {
        fun confirmedEmptyOutput(message: String): ModelFailure =
            ModelFailure(ModelFailureKind.INVALID_OUTPUT, message, null, true)

        /** Typed, so a loop can tell the model the tool does not exist instead of retrying blindly. */
        fun undeclaredTool(name: String, message: String): ModelFailure =
            ModelFailure(ModelFailureKind.INVALID_OUTPUT, message, null, false, name)
    }
}
