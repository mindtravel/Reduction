package com.mindtravel.reduction.plugin.model.support

import com.mindtravel.reduction.runtime.model.EndpointAnswer
import com.mindtravel.reduction.runtime.model.EndpointTarget
import com.mindtravel.reduction.runtime.model.ProbeFailure
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/** One answer from a probed address. */
class ProbeReply(val status: Int, val body: String) {
    val ok: Boolean get() = status in 200..299
    val json: JSONObject? by lazy { runCatching { JSONObject(body) }.getOrNull() }
}

/**
 * The requests a probe sends. Every one goes to the entry's own address: a redirect is returned as
 * an answer and never followed, so the key cannot travel to another host.
 */
class ProbeHttp(private val target: EndpointTarget, private val credential: Map<String, String>,
                private val protocolHeaders: Map<String, String> = emptyMap(), client: OkHttpClient? = null) {
    // Short limits: the user is waiting on a settings page, and a probe asks for one token at most.
    private val client = (client ?: OkHttpClient()).newBuilder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS).build()

    fun get(path: String): ProbeReply = send(path, emptyMap()) { it.get() }

    fun post(path: String, body: JSONObject, headers: Map<String, String> = emptyMap()): ProbeReply =
        send(path, headers) { it.post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())) }

    private fun send(path: String, headers: Map<String, String>, method: (Request.Builder) -> Request.Builder): ProbeReply {
        val request = Request.Builder().url(target.baseUrl.trimEnd('/') + path)
        // The credential goes last so no saved header can replace it.
        for ((name, value) in protocolHeaders + target.headers + headers + credential) request.header(name, value)
        return client.newCall(method(request).build()).execute().use { response ->
            ProbeReply(response.code, response.peekBody(MAX_BODY).string())
        }
    }

    private companion object { const val MAX_BODY = 4L * 1024 * 1024 }
}

/** How a model list spells a protocol, reduced to one form for comparison. */
fun protocolName(raw: String): String = raw.trim().lowercase(Locale.ROOT).replace('_', '-').replace(' ', '-')

/**
 * The protocols a model list names for [model]. Aggregating hosts tag each model with the
 * interface that serves it: a string, a list, or an object keyed by protocol.
 */
fun listedProtocols(listing: JSONObject?, model: String): List<String> {
    val rows = listing?.optJSONArray("data") ?: listing?.optJSONArray("models") ?: return emptyList()
    val row = (0 until rows.length()).mapNotNull(rows::optJSONObject).firstOrNull { it.optString("id") == model }
        ?: return emptyList()
    return PROTOCOL_FIELDS.flatMap { field ->
        when (val value = row.opt(field)) {
            is String -> listOf(value)
            is JSONArray -> (0 until value.length()).mapNotNull { value.opt(it) as? String }
            is JSONObject -> value.keys().asSequence().toList()
            else -> emptyList()
        }
    }.map(::protocolName).filter(String::isNotEmpty).distinct()
}

private val PROTOCOL_FIELDS = listOf("api", "apis", "protocol", "protocols", "endpoint_types", "supported_endpoint_types")

/**
 * Posts [body] and reads the answer as an adapter's finding. [alternative] may offer one other
 * body for a refusal. A session header the entry already names is sent, as a real request would.
 */
fun probeSpeak(http: ProbeHttp, target: EndpointTarget, path: String, body: JSONObject,
               alternative: (ProbeReply) -> JSONObject? = { null }, accepts: (JSONObject) -> Boolean): EndpointAnswer {
    fun post(content: JSONObject) = http.post(path, content,
        if (target.sessionHeader.isEmpty()) emptyMap() else mapOf(target.sessionHeader to UUID.randomUUID().toString()))
    var reply = post(body)
    if (!reply.ok) alternative(reply)?.let { reply = post(it) }
    return when {
        reply.ok && reply.json?.let(accepts) == true -> EndpointAnswer(true, status = reply.status)
        reply.status in setOf(401, 403) -> EndpointAnswer(false, ProbeFailure.REFUSED_KEY, reply.status)
        reply.ok || reply.status in 300..399 || reply.status in setOf(404, 405) ->
            EndpointAnswer(false, ProbeFailure.NOT_FOUND, reply.status)
        else -> EndpointAnswer(false, ProbeFailure.REJECTED, reply.status)
    }
}
