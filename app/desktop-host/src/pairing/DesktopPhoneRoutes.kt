package com.mindtravel.reduction.app.desktophost.pairing

import com.mindtravel.reduction.app.desktophost.http.DesktopUpdateRoutes
import com.mindtravel.reduction.data.sync.PersonalExchange
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.pc.PhoneUpdateRoutes
import org.json.JSONObject

/**
 * One handler for paired phone requests, whether they arrive on the desktop loopback service
 * or through the desktop's outbound relay tunnel. Only the source and credential check differ.
 */
class DesktopPhoneRoutes(
    private val sync: SealedPersonalExchange,
    private val updates: DesktopUpdateRoutes,
    private val onTransferApplied: (PersonalExchange.Result) -> Unit,
    private val onPaired: (SealedPersonalExchange.Pairing) -> Unit = {},
    private val authorizePeer: (String) -> Unit = { identity ->
        require(identity == sync.desktopControlIdentity()) { "当前配对的手机已经变化" }
    },
    private val handleControl: (String, JSONObject, Int) -> JSONObject = { _, _, _ ->
        error("电脑未接入工作区控制")
    },
) {
    data class Reply(val status: Int, val headers: Map<String, String>, val body: ByteArray)

    private val phonePaths = setOf("/personal/health", "/personal/pair", "/personal/join",
        "/personal/exchange", "/personal/parts", "/control/exchange") + PhoneUpdateRoutes.paths

    fun isPhonePath(path: String) = path in phonePaths

    fun handle(method: String, rawPath: String, rawQuery: String?, headers: Map<String, String>, body: ByteArray, fromRelay: Boolean): Reply? {
        if (rawPath !in phonePaths) return null
        val normalized = headers.entries.associate { it.key.lowercase() to it.value }
        if (!fromRelay && normalized["x-reduction"] != "1") return json(403, "{}")
        if (fromRelay) {
            if (rawPath == "/personal/pair") return json(404, "{}")
            if (rawPath != "/personal/join" && rawPath !in PhoneUpdateRoutes.paths) {
                if (!credentialValid(normalized["authorization"])) return json(401, """{"error":"not_authenticated"}""")
            }
            if (rawPath in PhoneUpdateRoutes.paths && !credentialValid(normalized["authorization"])) {
                return json(401, """{"error":"not_authenticated"}""")
            }
        }
        if (rawPath in PhoneUpdateRoutes.paths) {
            if (rawPath == PhoneUpdateRoutes.MANIFEST && rawQuery != null) return json(404, "{}")
            val reply = updates.reply(method, rawPath, rawQuery, normalized) ?: return json(404, "{}")
            return Reply(reply.status, reply.headers, reply.body)
        }
        if (rawQuery != null) return json(404, "{}")
        if (rawPath == "/personal/health") {
            if (method != "GET") return json(405, "{}")
            return json(200, sync.health().toString())
        }
        if (rawPath == "/personal/pair" && method != "POST") return json(405, "{}")
        if (rawPath != "/personal/pair" && rawPath != "/personal/health" && method != "POST") return json(405, "{}")
        val limit = bodyLimit(rawPath)
        if (body.size > limit) return json(413, "{}")
        return when (rawPath) {
            "/personal/pair" -> {
                val paired = runCatching { sync.pairDirect(JSONObject(String(body, Charsets.UTF_8))) }.getOrNull()
                    ?: return json(403, """{"error":"手机配对未通过"}""")
                Reply(200, mapOf("Content-Type" to "application/json; charset=utf-8", "Cache-Control" to "no-store"), paired.toString().toByteArray(Charsets.UTF_8))
            }
            "/personal/join" -> {
                val response = runCatching {
                    sync.acceptInvitation(JSONObject(String(body, Charsets.UTF_8))) { identity ->
                        authorizePeer(identity)
                        sync.currentPairing()?.let(onPaired)
                    }
                }.getOrElse { return json(400, "{}") }
                Reply(200, mapOf("Content-Type" to "application/json; charset=utf-8", "Cache-Control" to "no-store"), response.toString().toByteArray(Charsets.UTF_8))
            }
            "/control/exchange" -> {
                val response = try {
                    sync.acceptControl(JSONObject(String(body, Charsets.UTF_8))) { identity, clear ->
                        require(clear.optString("protocol") == PhoneAssistantEndpoint.PROTOCOL)
                        handleControl(identity, clear, clear.toString().toByteArray(Charsets.UTF_8).size)
                    }
                } catch (_: Exception) {
                    return json(403, "{}")
                }
                Reply(200, mapOf("Content-Type" to "application/json; charset=utf-8", "Cache-Control" to "no-store"), response.toString().toByteArray(Charsets.UTF_8))
            }
            "/personal/exchange", "/personal/parts" -> {
                val result = try {
                    sync.acceptTransfer(JSONObject(String(body, Charsets.UTF_8)), rawPath == "/personal/parts")
                } catch (error: Exception) {
                    Logs.add("Personal exchange rejected: " + error.javaClass.simpleName)
                    return json(400, """{"error":"个人库快照或配对无效"}""")
                }
                // Counts only, never content: how much each catalog commit moved and whether it was a delta.
                val reply = result.payload.toString().toByteArray(Charsets.UTF_8)
                result.traffic?.let { Logs.add("$it, bytes in=${body.size} out=${reply.size}") }
                if (result.changed) {
                    // Said aloud so a sync that never settles can be seen from the computer: which cards keep arriving.
                    System.err.println("Phone sync changed the library: " + result.cards.take(5).joinToString(",") +
                        " (" + result.cards.size + " cards)")
                    onTransferApplied(result)
                }
                Reply(200, mapOf("Content-Type" to "application/json; charset=utf-8", "Cache-Control" to "no-store"), reply)
            }
            else -> json(404, "{}")
        }
    }

    private fun credentialValid(header: String?): Boolean {
        val value = header?.let { raw ->
            val scheme = raw.substringBefore(' ', "")
            val token = raw.substringAfter(' ', "")
            if (scheme.equals("Bearer", ignoreCase = true)) token else ""
        }.orEmpty()
        return value.isNotEmpty() && sync.verifyRelayCredential(value)
    }

    private fun json(status: Int, body: String) =
        Reply(status, mapOf("Content-Type" to "application/json; charset=utf-8"), body.toByteArray(Charsets.UTF_8))

    companion object {
        fun bodyLimit(path: String): Int = when (path) {
            "/personal/join", "/personal/pair" -> 4096
            "/personal/parts" -> SealedPersonalExchange.MAX_PART_PACKET
            "/control/exchange" -> 17 * 1024 * 1024
            else -> 64 * 1024 * 1024
        }
    }
}
