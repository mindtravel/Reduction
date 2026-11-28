package com.mindtravel.reduction.model.chat

/** Tool batches available to one attempt, including all of its sequential material pages. */
class ToolRoundBudget(val limit: Int = WORKSPACE_LIMIT) {
    companion object {
        const val WORKSPACE_LIMIT = 24
    }

    init { require(limit >= 0) { "The tool round limit must be nonnegative" } }

    @Volatile
    var remaining: Int = limit
        private set

    private val lock = Any()
    private var sessionThread: Thread? = null
    private var finalReplyOffered = false

    /** Reserves one round immediately before dispatching a tool batch or a deterministic step. */
    fun trySpendRound(): Boolean = synchronized(lock) {
        check(sessionThread == null || sessionThread == Thread.currentThread()) {
            "A tool round budget cannot be spent by another thread during a session"
        }
        if (remaining == 0) return@synchronized false
        remaining--
        true
    }

    fun runSession(run: () -> Unit) {
        synchronized(lock) {
            check(sessionThread == null) { "A tool round budget cannot run concurrent sessions" }
            sessionThread = Thread.currentThread()
        }
        try {
            run()
        } finally {
            synchronized(lock) { sessionThread = null }
        }
    }

    fun offerFinalReply(): Boolean = synchronized(lock) {
        check(remaining == 0)
        if (finalReplyOffered) return@synchronized false
        finalReplyOffered = true
        true
    }
}
