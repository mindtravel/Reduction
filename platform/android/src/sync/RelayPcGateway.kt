package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.runtime.api.CancelSignal
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Base64
import java.util.concurrent.TimeUnit

open class RelayException(message: String, cause: Throwable? = null) : Exception(message, cause)
class RelayNotPaired(message: String = "电脑配对已失效，请重新扫码", cause: Throwable? = null) : RelayException(message, cause)

data class RelayResponse(val status: Int, val body: String = "")

/** The HTTPS legs of the relay. Kept behind an interface so its state machine is tested without a network. */
interface RelayTransport {
    fun info(base: String, cancellation: CancelSignal?): RelayResponse
    fun redeem(base: String, join: JSONObject, cancellation: CancelSignal?): RelayResponse
    fun sync(base: String, route: String, credential: String, payload: JSONObject?, cancellation: CancelSignal?): RelayResponse
    fun manifest(base: String, credential: String, cancellation: CancelSignal?): RelayResponse
    fun file(base: String, credential: String, name: String, offset: Long, destination: File,
             append: Boolean, cancellation: CancelSignal?): RelayResponse
}

/** Production HTTPS transport. It pins only the relay base and protocol header; content stays sealed. */
class HttpRelayTransport : RelayTransport {
    private val json = "application/json".toMediaType()

    override fun info(base: String, cancellation: CancelSignal?): RelayResponse =
        execute(get(base, "pair/info"), cancellation)

    override fun redeem(base: String, join: JSONObject, cancellation: CancelSignal?): RelayResponse {
        val body = JSONObject().put("join", Base64.getEncoder().encodeToString(join.toString().toByteArray(Charsets.UTF_8)))
        return execute(post(base, "pair/redeem", body.toString().toRequestBody(json), null), cancellation)
    }

    override fun sync(base: String, route: String, credential: String, payload: JSONObject?, cancellation: CancelSignal?): RelayResponse =
        if (route == "health") execute(get(base, "sync/health", credential), cancellation)
        else execute(post(base, "sync/$route", checkNotNull(payload).toString().toRequestBody(json), credential), cancellation)

    override fun manifest(base: String, credential: String, cancellation: CancelSignal?): RelayResponse =
        execute(get(base, "update/manifest", credential), cancellation)

    override fun file(base: String, credential: String, name: String, offset: Long, destination: File,
                      append: Boolean, cancellation: CancelSignal?): RelayResponse {
        val request = get(base, "update/file?name=$name", credential)
            .newBuilder().apply { if (offset > 0) header("Range", "bytes=$offset-") }.build()
        val call = fileClient.newCall(request)
        val subscription = cancellation?.onCancel(call::cancel)
        try {
            cancellation?.ensureActive()
            call.execute().use { response ->
                if (!response.isSuccessful) return RelayResponse(response.code)
                val body = response.body ?: return RelayResponse(response.code)
                destination.parentFile?.mkdirs()
                FileOutputStream(destination, append).use { output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            cancellation?.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                        }
                        output.fd.sync()
                    }
                }
                cancellation?.ensureActive()
                return RelayResponse(response.code)
            }
        } catch (error: Exception) {
            cancellation?.ensureActive()
            throw error
        } finally { subscription?.close() }
    }

    private fun execute(request: Request, cancellation: CancelSignal?): RelayResponse {
        val call = jsonClient.newCall(request)
        val subscription = cancellation?.onCancel(call::cancel)
        try {
            cancellation?.ensureActive()
            return call.execute().use { response ->
                val body = response.body?.string().orEmpty()
                cancellation?.ensureActive()
                RelayResponse(response.code, body)
            }
        } catch (error: Exception) {
            cancellation?.ensureActive()
            throw error
        } finally { subscription?.close() }
    }

    private fun get(base: String, path: String, credential: String? = null): Request =
        request("$base/$path", credential).get().build()

    private fun post(base: String, path: String, body: okhttp3.RequestBody, credential: String?): Request =
        request("$base/$path", credential).post(body).build()

    private fun request(url: String, credential: String?): Request.Builder =
        Request.Builder().url(url)
            .header(PROTOCOL_HEADER, PROTOCOL)
            .header("Accept", "application/json")
            .apply { if (credential != null) header("Authorization", "Bearer $credential") }

    private val jsonClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(65, TimeUnit.SECONDS)
        .writeTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val fileClient = jsonClient.newBuilder()
        .readTimeout(600, TimeUnit.SECONDS)
        .build()

    companion object {
        const val PROTOCOL = "reduction-relay-v2"
        const val PROTOCOL_HEADER = "X-Reduction-Relay"
    }
}

/** One relay identity: the saved base and library, plus the credential derived from the pairing key. */
internal class RelayPcGateway(
    private val identity: RelayIdentitySource,
    private val directory: RelayDirectory,
    private val transport: RelayTransport
) {
    data class Selected(val choice: RelayChoice, val identity: RelayIdentity)

    fun selected(): Selected? {
        val choice = directory.load() ?: return null
        val current = identity.current() ?: return null
        if (choice.library != current.library) return null
        return Selected(choice, current)
    }

    fun available(): Boolean = selected() != null

    fun library(base: String, cancellation: CancelSignal?): String {
        val response = transport.info(base, cancellation)
        if (response.status != 200) throw failure(response, "暂时无法读取电脑配对信息")
        val library = runCatching { JSONObject(response.body).getString("library") }
            .getOrElse { throw RelayException("转接服务没有返回电脑个人库") }
        return library
    }

    fun redeem(base: String, packet: JSONObject, cancellation: CancelSignal?): JSONObject {
        val response = transport.redeem(base, packet, cancellation)
        if (response.status != 200) throw failure(response, "暂时无法兑换电脑连接码")
        val body = runCatching { JSONObject(response.body) }.getOrElse { throw RelayException("电脑配对回执无效") }
        return when (val reply = body.opt("reply")) {
            is JSONObject -> reply
            is String -> runCatching { JSONObject(reply) }.getOrElse { throw RelayException("电脑配对回执无效") }
            else -> throw RelayException("电脑配对回执无效")
        }
    }

    fun request(route: String, payload: JSONObject?, cancellation: CancelSignal?): JSONObject {
        val selected = selected() ?: throw RelayNotPaired()
        val response = transport.sync(selected.choice.base, route, selected.identity.credential, payload, cancellation)
        if (response.status == 401) {
            directory.clear()
            throw RelayNotPaired()
        }
        if (response.status != 200) throw failure(response, "暂时无法连接已配对的电脑")
        return runCatching { JSONObject(response.body) }.getOrElse { throw RelayException("电脑返回的同步回执无效") }
    }

    fun manifest(cancellation: CancelSignal?): RelayResponse {
        val selected = selected() ?: throw RelayNotPaired()
        val response = transport.manifest(selected.choice.base, selected.identity.credential, cancellation)
        if (response.status == 401) {
            directory.clear()
            throw RelayNotPaired()
        }
        return response
    }

    fun file(name: String, offset: Long, destination: File, append: Boolean, cancellation: CancelSignal?): RelayResponse {
        val selected = selected() ?: throw RelayNotPaired()
        val response = transport.file(selected.choice.base, selected.identity.credential, name, offset,
            destination, append, cancellation)
        if (response.status == 401) {
            directory.clear()
            throw RelayNotPaired()
        }
        return response
    }

    fun signatureKey(): ByteArray? = identity.current()?.key

    private fun failure(response: RelayResponse, fallback: String): RelayException {
        val message = runCatching { JSONObject(response.body).optString("error") }.getOrDefault("")
        return when {
            response.status == 426 || message == "upgrade_required" -> RelayException("请更新电脑端和服务器后重新扫码")
            response.status == 503 || message == "computer_offline" -> RelayException("电脑暂时不在线")
            response.status == 401 || message == "not_paired" -> RelayNotPaired()
            else -> RelayException(fallback)
        }
    }
}
