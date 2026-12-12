package com.mindtravel.reduction.plugin.standard.settings.account

import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

private const val ACCOUNT_HOST = "ai.7-sunday.com"

/** The service credential and device proof never form part of a presentation or browser URL. */
class AccountDeviceClient(
    private val platform: String,
    private val store: AccountSessionStore,
    private val transport: (String, JSONObject?, String?, CancelSignal?) -> AccountResponse = ::accountRequest,
    private val now: () -> Long = System::currentTimeMillis
) {
    private class Attempt(val code: String, val expiry: Long, val interval: Long, var next: Long)
    private class DeviceSession(val token: String, val expiry: Long, val owner: String?)
    private data class Identity(val id: String, val username: String)
    private var attempt: Attempt? = null
    private var username: String? = null
    private var verifiedToken: String? = null
    private var checkedUntil = 0L

    init { require(platform == "android" || platform == "desktop") }

    /** Native routing pin only. This stable account ID survives a renewed bearer. */
    fun sessionOwner(): String? = runCatching { decodeSession()?.takeIf { it.expiry > now() }?.owner }.getOrNull()

    /** Sends only the existing sealed personal-library or workspace packets to the fixed account service. */
    fun relay(route: String, owner: String, packet: JSONObject?, signal: CancelSignal?): JSONObject {
        require(route in setOf("health", "join", "exchange", "parts", "control"))
        require((route == "health") == (packet == null))
        val session = synchronized(this) { storedSession()?.takeIf { it.owner == owner } }
            ?: error("请登录已连接此电脑的账户")
        signal?.ensureActive()
        val reply = transport("sync/$route", packet, session.token, signal)
        signal?.ensureActive()
        synchronized(this) {
            check(storedSession()?.token == session.token) { "账户登录已变化" }
            if (reply.status == 401) clear()
        }
        check(reply.status == 200) {
            when (reply.status) {
                401 -> "账户登录已过期，请重新登录"
                403 -> "该账户没有这台电脑的同步权限"
                409 -> "电脑个人库已变化，请核对配对"
                else -> "暂时无法连接已授权的电脑"
            }
        }
        return try { reply.json() } catch (_: Exception) { error("电脑返回的同步回执无效") }
    }

    @Synchronized
    fun perform(action: String): AccountAction = try {
        when (action) {
            "status" -> AccountAction(status())
            "start" -> begin()
            "poll" -> AccountAction(poll())
            "cancel" -> { attempt = null; AccountAction(status()) }
            "logout" -> AccountAction(logout())
            else -> AccountAction(view("unavailable", "invalid-action"))
        }
    } catch (_: Exception) {
        // A transport, JSON or platform store error can contain request data. Report only the category.
        AccountAction(attempt?.let { pending(it, "service-unavailable") }
            ?: view("unavailable", "service-unavailable", canLogout = true))
    }

    @Synchronized
    fun browserUnavailable(): AccountAction {
        attempt = null
        return AccountAction(view("signed-out", "browser-unavailable"))
    }

    private fun begin(): AccountAction {
        if (storedSession() != null) return AccountAction(status())
        val reply = request("device/start", JSONObject().put("client", platform), null)
        check(reply.status == 200)
        val data = reply.json()
        val code = secret(data.getString("device_code"))
        val userCode = data.getString("user_code")
        require(userCode.matches(Regex("[A-Za-z0-9-]{4,40}")))
        val url = URI(data.getString("verification_uri_complete"))
        require(url.scheme == "https" && url.rawAuthority == ACCOUNT_HOST &&
            url.rawPath == "/Reduction/account/device" && url.rawQuery == null && url.fragment == userCode)
        val interval = data.getLong("interval").also { require(it in 1..60) } * 1_000
        val current = now()
        val value = Attempt(code, current + data.getLong("expires_in").also { require(it in 1..600) } * 1_000,
            interval, current + interval)
        attempt = value
        return AccountAction(pending(value), url)
    }

    private fun poll(): JSONObject {
        val local = attempt ?: return status()
        val current = now()
        if (current >= local.expiry) {
            attempt = null
            return view("signed-out", "expired")
        }
        if (current < local.next) return pending(local)
        local.next = current + local.interval
        val reply = request("device/token", JSONObject().put("device_code", local.code), null)
        if (reply.status == 202 && reply.json().optString("error") == "authorization_pending") return pending(local)
        if (reply.status == 429) {
            local.next = current + (reply.retryAfterSeconds?.coerceIn(1, 60) ?: 5) * 1_000
            return pending(local)
        }
        if (reply.status in setOf(400, 403, 410)) {
            attempt = null
            return view("signed-out", "approval-ended")
        }
        check(reply.status == 200)
        attempt = null
        val body = reply.json()
        require(body.getString("token_type") == "Bearer")
        val token = secret(body.getString("access_token"))
        val identity = identity(body)
        val expiry = now() + body.getLong("expires_in").also { require(it in 1..2_678_400) } * 1_000
        try {
            saveSession(token, expiry, identity.id)
        } catch (failure: Exception) {
            runCatching { request("logout", JSONObject(), token) }
            throw failure
        }
        username = identity.username
        verifiedToken = token
        checkedUntil = now() + 60_000
        return view("signed-in", name = identity.username, canLogout = true)
    }

    private fun status(): JSONObject {
        val pending = attempt
        if (pending != null) {
            if (now() < pending.expiry) return pending(pending)
            attempt = null
            return view("signed-out", "expired")
        }
        val session = storedSession() ?: return view("signed-out")
        if (session.token == verifiedToken && now() < checkedUntil && username != null)
            return view("signed-in", name = username, canLogout = true)
        val reply = request("session", null, session.token)
        if (reply.status == 401 || reply.status == 403) {
            clear()
            return view("signed-out", "expired")
        }
        check(reply.status == 200)
        val identity = identity(reply.json())
        if (session.owner != null && session.owner != identity.id) {
            clear()
            return view("signed-out", "expired")
        }
        if (session.owner == null) saveSession(session.token, session.expiry, identity.id)
        username = identity.username
        verifiedToken = session.token
        checkedUntil = now() + 60_000
        return view("signed-in", name = username, canLogout = true)
    }

    private fun logout(): JSONObject {
        val token = runCatching { storedSession()?.token }.getOrNull()
        attempt = null
        clear()
        val revoked = token == null || runCatching { request("logout", JSONObject(), token).status in setOf(204, 401, 403) }
            .getOrDefault(false)
        return view("signed-out", if (revoked) "" else "revocation-unconfirmed")
    }

    private fun clear() {
        store.clear()
        username = null
        verifiedToken = null
        checkedUntil = 0
    }

    private fun storedSession(): DeviceSession? {
        val session = decodeSession() ?: return null
        if (session.expiry <= now()) { clear(); return null }
        return session
    }

    /** Local identity reads never wait for the account action monitor's network work. */
    private fun decodeSession(): DeviceSession? {
        val json = store.load()?.let(::JSONObject) ?: return null
        val expiry = json.getLong("expiresAt")
        val owner = json.optString("owner").ifEmpty { null }
        return DeviceSession(secret(json.getString("token")), expiry, owner)
    }

    private fun saveSession(token: String, expiry: Long, owner: String) =
        store.save(JSONObject().put("token", token).put("expiresAt", expiry).put("owner", owner).toString())

    private fun request(route: String, payload: JSONObject?, token: String?): AccountResponse =
        transport(route, payload, token, null)

    private fun pending(value: Attempt, message: String = ""): JSONObject = view("pending", message)
        .put("pollAfterMs", (value.next - now()).coerceIn(500L, 60_000L))

    private fun view(status: String, message: String = "", name: String? = null, canLogout: Boolean = false) =
        JSONObject().put("status", status).put("message", message).put("username", name.orEmpty()).put("canLogout", canLogout)

    private fun secret(raw: String): String {
        require(raw.matches(Regex("[A-Za-z0-9._~-]{24,1024}")))
        return raw
    }

    private fun identity(body: JSONObject): Identity {
        val account = body.getJSONObject("account")
        val id = account.getString("id")
        val name = account.getString("username")
        require(id.matches(Regex("[A-Za-z0-9_-]{1,128}")))
        require(name.isNotBlank() && name.length <= 254 && name.none(Char::isISOControl))
        return Identity(id, name)
    }
}

/** Only native hosts consume browserUrl. The host returns presentation to the application page. */
class AccountAction(val presentation: JSONObject, val browserUrl: URI? = null)

interface AccountSessionStore {
    fun load(): String?
    fun save(value: String)
    fun clear()
}

class AccountResponse(val status: Int, private val body: String = "", val retryAfterSeconds: Int? = null) {
    fun json(): JSONObject = JSONObject(body)
}

internal fun accountRequest(route: String, payload: JSONObject?, token: String?, signal: CancelSignal? = null): AccountResponse {
    return accountRequestAt("https://$ACCOUNT_HOST/Reduction/account/api/$route", route, payload, token, signal)
}

private val accountHttp = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(8, TimeUnit.SECONDS).writeTimeout(0, TimeUnit.MILLISECONDS)
    .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build()

/** Transport seam for isolated loopback tests. Production accountRequest pins the HTTPS origin above. */
internal fun accountRequestAt(url: String, route: String, payload: JSONObject?, token: String?, signal: CancelSignal?): AccountResponse {
    signal?.ensureActive()
    val request = Request.Builder().url(url).header("Accept", "application/json")
    if (token != null) request.header("Authorization", "Bearer $token")
    if (payload != null) {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        check(bytes.size <= accountBodyLimit(route))
        request.post(bytes.toRequestBody("application/json".toMediaType()))
    }
    val client = if (route.startsWith("sync/")) accountHttp.newBuilder().readTimeout(65, TimeUnit.SECONDS).build() else accountHttp
    val call = client.newCall(request.build())
    val cancellation = signal?.onCancel(call::cancel)
    try {
        signal?.ensureActive()
        return call.execute().use { response ->
            val body = response.body?.byteStream()?.use {
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(2_048)
                while (true) {
                    signal?.ensureActive()
                    val count = it.read(buffer)
                    if (count < 0) break
                    check(output.size() + count <= accountBodyLimit(route))
                    output.write(buffer, 0, count)
                }
                output.toString("UTF-8")
            }.orEmpty()
            signal?.ensureActive()
            AccountResponse(response.code, body, response.header("Retry-After")?.toIntOrNull())
        }
    } catch (error: Exception) {
        signal?.ensureActive()
        throw error
    } finally {
        cancellation?.close()
    }
}

private fun accountBodyLimit(route: String): Int = when (route) {
    "pair/redeem" -> 8_192
    "sync/health", "sync/join" -> 4_096
    "sync/exchange" -> 64 * 1024 * 1024
    "sync/parts" -> 2 * 1024 * 1024
    "sync/control" -> 17 * 1024 * 1024
    else -> 16_384
}
