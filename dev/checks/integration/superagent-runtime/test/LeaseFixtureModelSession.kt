package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Test-local lease session; mirrors the Responses stream and release lifecycle without a vendor plugin. */
internal class LeaseFixtureModelSession(
    private val case: String,
    private val requests: AtomicInteger,
    private val leases: AtomicInteger,
    private val releaseAllowed: AtomicBoolean,
    private val closedCallback: () -> Unit
) : ModelSession {
    override val binding = ModelBinding("fixture", "fixture", "binding")
    private var leasePending = false
    private var closed = false
    override fun negotiate(input: ModelInput) = ModelPlan(ToolEnforcement.AUTO)
    override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
        val first = requests.incrementAndGet() == 1
        if (input.tools.isNotEmpty()) leasePending = true
        if (first && case != "first") {
            emit(ChatStreamEvent.ToolCallDelta(0, "route", "orchestrator_route", "{}"))
            emit(ChatStreamEvent.Finished("tool_calls")); emit(ChatStreamEvent.Done); return
        }
        if (!first && case == "incomplete") throw ModelFailure(ModelFailureKind.INCOMPLETE, "fixture response incomplete")
        if (!first && case == "refusal") {
            emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
            throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型未返回内容或工具调用")
        }
        emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
        val empty = ModelFailure.confirmedEmptyOutput("模型未返回内容或工具调用")
        if (leasePending && !releaseAllowed.get()) {
            leases.incrementAndGet()
            empty.addSuppressed(ModelFailure(ModelFailureKind.CLEANUP_FAILED, "lease release not confirmed"))
        }
        throw empty
    }
    override fun importContinuation(value: ModelContinuation) {}
    override fun exportContinuation(): ModelContinuation? = null
    override fun close() {
        if (closed) return
        if (leasePending) {
            leases.incrementAndGet()
            if (!releaseAllowed.get()) throw ModelFailure(ModelFailureKind.CLEANUP_FAILED, "lease release not confirmed")
            leasePending = false
        }
        closed = true; closedCallback()
    }
}
