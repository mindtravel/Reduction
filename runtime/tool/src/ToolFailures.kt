package com.mindtravel.reduction.runtime.tool

/**
 * A host check, not the tool's own work, found that the workspace no longer supports this
 * invocation: the binding changed, the assignment ended or the run was revoked. The turn must
 * stop with the same failure; it is not the model's to correct.
 */
internal class ToolInvocationAborted(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
