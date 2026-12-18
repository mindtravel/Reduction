package com.mindtravel.reduction.runtime.api

open class ApiException(message: String, cause: Throwable? = null) : Exception(message, cause)

open class HttpStatusException(val status: Int, message: String) : ApiException(message)

/** The provider refused the request because the conversation sent with it is longer than the model accepts. */
class ContextTooLongException(status: Int, message: String) : HttpStatusException(status, message)

/** The request never got an answer: no connection, a timeout, or a server too busy to reply. Worth trying again. */
class NetworkException(message: String, cause: Throwable? = null) : ApiException(message, cause)

/**
 * The service stopped serving this account: its balance is used up, or its plan's usage window is
 * full. Every adapter reports its own refusal as this one type, and nothing retries it or quietly
 * switches to another model, because the person has to act (top up, or wait) before work continues.
 */
class QuotaExhaustedException(
    /** The service as the person knows it, for example the provider's display name or its host. */
    val service: String,
    val kind: Kind,
    /** When the plan's usage comes back, when the service said so. */
    val resetsAt: java.time.Instant? = null,
    cause: Throwable? = null,
) : ApiException(sentence(service, kind, resetsAt), cause) {
    enum class Kind { BALANCE, USAGE }

    companion object {
        fun sentence(service: String, kind: Kind, resetsAt: java.time.Instant?,
                     zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
                     now: java.time.Instant = java.time.Instant.now()): String {
            val name = service.ifBlank { "模型服务" }
            return when (kind) {
                Kind.BALANCE -> "$name 余额不足，已停止。充值后可继续。"
                Kind.USAGE -> if (resetsAt == null) "$name 额度已用完，已停止。额度恢复后可继续。"
                    else "$name 额度已用完，已停止。预计 ${clock(resetsAt, zone, now)} 恢复。"
            }
        }

        // Today's time alone reads best; another day also names the date.
        private fun clock(at: java.time.Instant, zone: java.time.ZoneId, now: java.time.Instant): String {
            val local = at.atZone(zone)
            val pattern = if (local.toLocalDate() == now.atZone(zone).toLocalDate()) "HH:mm" else "M月d日 HH:mm"
            return local.format(java.time.format.DateTimeFormatter.ofPattern(pattern))
        }
    }
}
