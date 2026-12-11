package com.mindtravel.reduction.runtime.tool

import com.mindtravel.reduction.runtime.api.HttpStatusException
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONException
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException

/**
 * A host check, not the tool's own work, found that the workspace no longer supports this
 * invocation: the binding changed, the assignment ended or the run was revoked. The turn must
 * stop with the same failure; it is not the model's to correct.
 */
internal class ToolInvocationAborted(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * One stable answer for every exception a tool invocation raises: the model receives a failed
 * tool result it can react to instead of the whole turn ending. Cancellation and host aborts
 * never pass through here.
 */
internal object ToolFailures {
    private val header = Regex(
        "(?i)\\b(authorization|proxy-authorization|api[-_]?key|x-api-key|token|secret|password)\\b\\s*[:=]\\s*([^\\s,;]+)"
    )
    private val bearer = Regex("(?i)\\bbearer\\s+[\\w.~+/=-]+")

    fun resultFor(error: Throwable): ToolExecution =
        ToolExecution(ModelText.text("runtime/tool/failure/prefix") + reason(error),
            status = ToolExecution.Status.FAILED, errorCode = codeFor(error))

    fun codeFor(error: Throwable): String = when (error) {
        is ToolProblem -> error.code
        is FileNotFoundException, is NoSuchFileException -> "not_found"
        is AccessDeniedException -> "permission"
        is NetworkException, is IOException -> "network"
        is HttpStatusException -> "http_${error.status}"
        is SecurityException -> "permission"
        is IllegalArgumentException, is JSONException -> "invalid_arguments"
        else -> "tool_failure"
    }

    /** The model sees the reason but never credential headers or bearer secrets a failure may carry. */
    private fun reason(error: Throwable): String {
        val message = error.message?.takeIf(String::isNotBlank) ?: error.javaClass.simpleName
        return message.replace(bearer, "Bearer <redacted>").replace(header) { "${it.groupValues[1]}: <redacted>" }
    }
}
