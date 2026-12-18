package com.mindtravel.reduction.runtime.lifecycle.model

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession

import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile

/** Select at each request boundary; keep an already negotiated request and its resources together. */
class SelectingModelSession(
    private val selection: () -> RoleModelProfile,
    private val open: (RoleModelProfile) -> ModelSession,
    private val checkActive: () -> Unit
) : ModelSession {
    private var selected = run { checkActive(); selection() }
    private var current = open(selected)
    private val owned=java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ModelSession,Boolean>()).apply{add(current)}
    private var closed = false
    private var closing=false
    private var cleanupUnconfirmed=false
    override val binding get() = current.binding
    override val reusableAcrossTurns get() = current.reusableAcrossTurns
    override val runsWholeTask get() = current.runsWholeTask
    private fun requireUsable() {
        check(!closed && !closing) { "Model session is closed or closing" }
        if(cleanupUnconfirmed)throw ModelFailure(ModelFailureKind.CLEANUP_FAILED,"A role-model cleanup remains unconfirmed")
    }
    override fun negotiate(input: ModelInput): ModelPlan {
        requireUsable(); input.cancellation.ensureActive(); checkActive()
        val next = selection()
        if (next != selected) {
            val replacement = open(next)
            owned.add(replacement)
            var oldClosing=false
            try {
                if (replacement.binding == current.binding)
                    current.exportContinuation()?.let(replacement::importContinuation)
                oldClosing=true;current.close();owned.remove(current)
            } catch (failure: Throwable) {
                if(oldClosing)cleanupUnconfirmed=true
                try { replacement.close();owned.remove(replacement) } catch (cleanup: Throwable) {
                    cleanupUnconfirmed=true;failure.addSuppressed(cleanup)
                }
                throw failure
            }
            current = replacement; selected = next
        }
        return current.negotiate(input)
    }
    override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
        requireUsable(); input.cancellation.ensureActive(); checkActive()
        // A settings edit after negotiation cannot switch a request midway through its protocol.
        current.stream(input, emit)
    }
    override fun importContinuation(value: ModelContinuation) {
        requireUsable(); current.importContinuation(value)
    }
    override fun exportContinuation(): ModelContinuation? {
        requireUsable(); return current.exportContinuation()
    }
    override fun close() {
        if(closed)return
        closing=true
        var failure:Throwable?=null
        for(model in owned.toList())try { model.close();owned.remove(model) } catch(problem:Throwable) {
            if(failure==null)failure=problem else failure!!.addSuppressed(problem)
        }
        if(failure!=null){cleanupUnconfirmed=true;throw failure!!}
        closed=true;cleanupUnconfirmed=false
    }
}
