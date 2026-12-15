package com.mindtravel.reduction.runtime.api.diagnostics

/**
 * Optional stage timing hook for the synthetic shell-start benchmark. It records only a stage
 * name and elapsed nanoseconds, never commands, paths or file content. Production leaves it off.
 */
object WorkspaceStageProbe {
    @Volatile var sink: ((String, Long) -> Unit)? = null

    inline fun <T> measure(stage: String, work: () -> T): T {
        val target = sink ?: return work()
        val start = System.nanoTime()
        try { return work() } finally { target(stage, System.nanoTime() - start) }
    }

    fun record(stage: String, elapsedNanos: Long) {
        sink?.invoke(stage, elapsedNanos)
    }
}
