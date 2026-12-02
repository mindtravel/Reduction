package com.mindtravel.reduction.core

/** Runs an operation with the cancellation and retry budget supplied by its caller. */
interface ToolOperationRetry {
    fun <T> run(operation: () -> T): T
}
