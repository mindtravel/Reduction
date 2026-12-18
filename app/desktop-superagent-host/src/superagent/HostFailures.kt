package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.latestReport
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.quotaFailure
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.transientFailure
import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.HttpStatusException
import com.mindtravel.reduction.runtime.api.NetworkException
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.CancellationException

/** A failure the host can state without asking the worker model what happened. */
data class HostFailure(val code: String, val userMessage: String, val detail: String) {
    val detailLine: String get() = readableDetail(detail)
    private fun detailSuffix(): String {
        val line = detailLine
        if (line.isEmpty() || normalized(userMessage).contains(normalized(line))) return ""
        return "：" + line
    }
    /** The relay carries both the stable code, the plain sentence and one readable detail line. */
    val display: String get() = "$userMessage（$code）" + detailSuffix()
    /** The master's sentence uses the same readable detail without the internal code. */
    val sentence: String get() = userMessage + detailSuffix()

    companion object {
        const val LAUNCH = "execution_environment_unavailable"
        const val MODEL = "model_request_failed"
        const val STOPPED = "ticket_stopped"
        const val QUOTA = "model_quota_exhausted"
        fun launch(detail: String) = HostFailure(LAUNCH, "执行环境没能启动", detail)
        fun model(detail: String, reason: String? = null) = HostFailure(MODEL,
            if (reason.isNullOrBlank()) "模型请求失败" else "模型请求失败：$reason", detail)
        fun stopped(detail: String) = HostFailure(STOPPED, "被停止", detail)
        /** The service's own sentence already says what stopped and what brings it back. */
        fun quota(sentence: String, detail: String) = HostFailure(QUOTA, sentence, detail)

        private fun normalized(value: String) = value.replace(Regex("\\s+"), " ").trim()

        /** First nonblank line, whitespace collapsed, home prefix shortened to ~, at most 160 characters. */
        fun readableDetail(detail: String): String {
            val first = detail.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return ""
            var text = first.replace(Regex("[\\s\\u00a0]+"), " ").trim()
            val home = System.getProperty("user.home").orEmpty().trimEnd('/', '\\')
            if (home.isNotEmpty()) {
                val variants = listOf(home, home.replace('\\', '/'), home.replace('/', '\\'))
                    .distinct().sortedByDescending(String::length)
                for (prefix in variants) {
                    if (text.contains(prefix, ignoreCase = true))
                        text = text.replace(prefix, "~", ignoreCase = true)
                }
            }
            val points = text.codePoints().limit(160).toArray()
            return String(points, 0, points.size)
        }
    }
}

/** The worker turn fails with the host's sentence rather than an English stack-like string. */
class HostFailureException(val failure: HostFailure, cause: Throwable? = null, message: String = failure.display) :
    RuntimeException(message, cause)

/**
 * Turns host facts into one stored cause per ticket and one direct conversation line. The full
 * detail stays in the ticket record and diagnostics; the user sees the sentence and its first line.
 */
class HostFailures(
    private val observe: (String, JSONObject) -> Unit = { _, _ -> },
    private val announce: (String) -> Unit = {},
    /** A stop has no master turn to replace; the host states it as its own conversation line. */
    private val notice: (String) -> Unit = {},
    private val sanitize: (String) -> String = { it },
) {
    fun fail(runtime: WorkspaceRuntime, ticketId: String, failure: HostFailure, cause: Throwable? = null): Throwable {
        record(runtime, ticketId, failure)
        announce(sanitize(failure.sentence))
        return HostFailureException(failure, cause, sanitize(failure.display))
    }

    /**
     * Keeps the transport class of a passing failure so the executor still retries it. A passing
     * failure is recorded for diagnosis but never announced before the retries have settled.
     */
    fun model(runtime: WorkspaceRuntime, ticketId: String, failure: Throwable, detail: String): Throwable {
        if (failure is CancellationException) return failure
        // The model loop corrects an undeclared tool itself; it is neither a ticket failure nor a request retry.
        if (failure is com.mindtravel.reduction.runtime.api.model.ModelFailure && failure.undeclaredTool != null) return failure
        quotaFailure(failure)?.let { quota ->
            val host = HostFailure.quota(quota.message.orEmpty(), detail)
            record(runtime, ticketId, host)
            announce(sanitize(host.sentence))
            return HostFailureException(host, failure, sanitize(host.display))
        }
        val reason = if (failure is ApiException) detail.take(180).takeIf(String::isNotBlank) else null
        val host = HostFailure.model(detail, reason)
        record(runtime, ticketId, host)
        val transient = transientFailure(failure)
        if (!transient) announce(sanitize(host.sentence))
        val display = sanitize(host.display)
        return when {
            failure is HttpStatusException -> HttpStatusException(failure.status, display)
            transient -> NetworkException(display, failure)
            else -> HostFailureException(host, failure, display)
        }
    }

    fun stopped(runtime: WorkspaceRuntime, ticketId: String, detail: String) {
        val host = HostFailure.stopped(detail)
        record(runtime, ticketId, host)
        notice(sanitize(host.sentence))
    }

    private fun record(runtime: WorkspaceRuntime, ticketId: String, failure: HostFailure) {
        val at = instantTime(Instant.now())
        val assignment = runCatching { runtime.store.tickets.get(ticketId)?.assignments?.lastOrNull()?.id }.getOrNull()
        runCatching {
            runtime.store.set(key(ticketId), JSONObject().put("code", failure.code)
                .put("user_message", failure.userMessage).put("detail", failure.detail)
                .put("message", sanitize(failure.display)).put("at", at)
                .also { if (assignment != null) it.put("assignment", assignment) })
        }
        runCatching {
            observe("host.failure", JSONObject().put("ticketId", ticketId).put("code", failure.code)
                .put("message", failure.userMessage).put("detail", failure.detail).put("at", at))
        }
    }

    companion object {
        private const val PREFIX = "host-failure:"
        private fun key(ticketId: String) = PREFIX + ticketId

        /** The cause only belongs to the current failed report; a later retry replaces it. */
        fun read(runtime: WorkspaceRuntime, ticket: Ticket): JSONObject? {
            val raw = runCatching { runtime.store.get(key(ticket.id)) }.getOrNull() ?: return null
            val record = when (raw) {
                is JSONObject -> raw
                else -> runCatching { JSONObject(raw.toString()) }.getOrNull() ?: return null
            }
            val current = if (record.optString("code") == HostFailure.STOPPED)
                ticket.ended?.by == "human" || ticket.ended?.outcome == "stopped"
            else {
                val report = latestReport(ticket)
                val sentence = record.optString("user_message")
                report?.state == "failed" && sentence.isNotEmpty() && report.summary.contains(sentence)
            }
            return record.takeIf { current }
        }
    }
}
