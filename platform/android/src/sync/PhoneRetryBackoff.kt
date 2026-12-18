package com.mindtravel.reduction.platform.android.sync

/**
 * Waits between attempts of one paired request: 0.5, 1, 2, 4, 8 seconds, never beyond the budget.
 * The default budget outlasts a desktop tunnel reconnect (its own backoff is 1–5 seconds).
 */
internal class PhoneRetryBackoff(
    private val budgetMs: Long,
    firstDelayMs: Long = FIRST_DELAY_MS,
    private val maxDelayMs: Long = MAX_DELAY_MS,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val started = now()
    private var delay = firstDelayMs

    /** The next pause, or null once another pause would pass the budget. */
    fun next(): Long? {
        val elapsed = now() - started
        if (budgetMs <= 0 || elapsed + delay > budgetMs) return null
        return delay.also { delay = minOf(delay * 2, maxDelayMs) }
    }

    companion object {
        const val BUDGET_MS = 20_000L
        const val FIRST_DELAY_MS = 500L
        const val MAX_DELAY_MS = 8_000L
    }
}
