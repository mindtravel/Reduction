package com.mindtravel.reduction.app.desktophost.host

import java.util.concurrent.atomic.AtomicBoolean

/** One local user's selection for one existing ticket. Neither titles nor window focus identify a conversation. */
internal class SelectedDesktop private constructor(private val target: Identity, private val request: String) {
    enum class App { CODEX, ANTIGRAVITY }
    enum class Outcome { STOPPED, RECEIVED, UNKNOWN }

    data class Identity(
        val app: App, val pid: Long, val processStart: Long, val window: Long,
        val account: String, val project: String, val thread: String, val editor: String
    ) {
        override fun toString() = app.name
        fun valid() = pid > 0 && processStart > 0 && window != 0L &&
            listOf(account,project,thread,editor).all { it.isNotBlank() }
    }

    data class Observation(val identity: Identity, val empty: Boolean?, val idle: Boolean?)
    class Receipt(val target: Identity, val request: String, val run: String)
    sealed interface Delivery {
        data object Refused : Delivery
        class Sent(val receipt: Receipt?) : Delivery
    }

    /** A transport that can only type and press Enter in separate operations must not implement this port. */
    interface Port {
        fun observe(): Observation?
        fun submitIfUnchanged(expected: Observation, request: String, instruction: String): Delivery
    }

    private val used = AtomicBoolean()

    fun send(port: Port?, instruction: String): Outcome {
        if (!used.compareAndSet(false,true) || port == null || instruction.isBlank()) return Outcome.STOPPED
        val expected = Observation(target, empty=true, idle=true)
        val live = try { port.observe() } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            return Outcome.STOPPED
        }
        if (live != expected) return Outcome.STOPPED
        val delivery = try { port.submitIfUnchanged(expected,request,instruction) } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            return Outcome.UNKNOWN
        }
        if (delivery !is Delivery.Sent) return Outcome.STOPPED
        val receipt = delivery.receipt ?: return Outcome.UNKNOWN
        return if (receipt.target == target && receipt.request == request && receipt.run.isNotBlank()) Outcome.RECEIVED
            else Outcome.UNKNOWN
    }

    companion object {
        /** Caller supplies explicitly selected identities from the trusted local picker, never model arguments. */
        fun select(selected: List<Identity>, request: String): SelectedDesktop? {
            val target = selected.singleOrNull() ?: return null
            return if (target.valid() && request.isNotBlank()) SelectedDesktop(target,request) else null
        }
    }
}
