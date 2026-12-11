package com.mindtravel.reduction.app.desktophost.pairing

import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.json.JSONObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * The paired-phone records in the personal library are the only allowlist. When pairing or
 * removal changes them, this tells the server and keeps the last failure visible until it is
 * retried successfully, so a local removal cannot silently leave the server allowing a phone.
 */
internal class RelayAllowlist(
    private val store: PersonalStore,
    private val endpoint: () -> String? = { System.getenv("REDUCTION_RELAY_API")?.trim()?.trimEnd('/') },
    private val token: () -> String? = { System.getenv("REDUCTION_RELAY_TOKEN")?.trim() },
    private val attempts: Int = 3,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val send: (String, String, String?) -> Int = ::post,
) {
    fun allow(phone: String, credentialDigest: String) =
        update("allow", JSONObject().put("phone", phone).put("credentialDigest", credentialDigest))

    fun revoke(phone: String) = update("revoke", JSONObject().put("phone", phone))

    fun status(): JSONObject = store.transaction {
        JSONObject().put("pending", meta(PENDING))
            .putOpt("error", meta(ERROR))
            .put("configured", endpoint() != null)
    }

    private fun update(action: String, body: JSONObject) {
        val base = endpoint() ?: run {
            store.transaction {
                setMeta(PENDING, JSONObject().put("action", action).put("body", body).toString())
                setMeta(ERROR, "relay_endpoint_unconfigured")
            }
            return
        }
        val url = "$base/relay/$action"
        store.transaction {
            setMeta(PENDING, JSONObject().put("action", action).put("body", body).toString())
        }
        var last: String? = null
        repeat(attempts) { attempt ->
            val code = runCatching { send(url, body.toString(), token()) }.getOrElse {
                last = it.javaClass.simpleName
                -1
            }
            if (code in 200..299) {
                store.transaction {
                    setMeta(PENDING, null)
                    setMeta(ERROR, null)
                }
                return
            }
            if (code >= 0) last = "http_$code"
            if (attempt + 1 < attempts) sleep(250L shl attempt)
        }
        store.transaction {
            setMeta(ERROR, last ?: "relay_request_failed")
        }
    }

    private companion object {
        const val PENDING = "relay.allow.pending"
        const val ERROR = "relay.allow.error"

        fun post(url: String, body: String, token: String?): Int {
            val request = HttpRequest.newBuilder(URI(url))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json")
                .header("X-Reduction-Relay", "reduction-relay-v2")
                .apply { token?.let { header("Authorization", "Bearer $it") } }
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
            return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build()
                .send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
        }
    }
}
