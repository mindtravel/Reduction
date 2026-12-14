package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.BuildConfig
import com.mindtravel.reduction.runtime.api.pc.PhoneUpdateRoutes
import java.net.URI
import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import org.json.JSONObject
import java.util.concurrent.CancellationException

/** Direct SSH pairing is local to the paired desktop and has no account relay action. */
internal enum class PhoneBackendRoute(val path: String, val accountAction: String? = null) {
    HEALTH("/personal/health", "health"),
    PAIR("/personal/pair"),
    JOIN("/personal/join", "join"),
    EXCHANGE("/personal/exchange", "exchange"),
    PARTS("/personal/parts", "parts"),
    CONTROL("/control/exchange", "control")
}

internal class PhoneBackendEndpoint(val port: Int, windows: Boolean = false) {
    init {
        require(port in 1..65535) { "Invalid paired backend port" }
    }

    private fun url(path: String, query: String? = null): String =
        URI("http", null, BuildConfig.PHONE_BACKEND_HOST, port, path, query, null).toASCIIString()

    private val curl = if (windows) BuildConfig.REMOTE_WINDOWS_CURL else BuildConfig.REMOTE_POSIX_CURL

    private fun request(path: String, options: String, query: String? = null, timeout: Int = 60): String =
        """$curl -s -m $timeout --noproxy "*" -H "X-Reduction: 1"$options ${url(path, query)}"""

    fun command(route: PhoneBackendRoute): String {
        val body = if (route == PhoneBackendRoute.HEALTH) "" else """ -H "Content-Type: application/json" --data-binary @-"""
        return request(route.path, body)
    }

    fun updateManifestCommand(): String =
        request(PhoneUpdateRoutes.MANIFEST, " -S -w \"\\n%{http_code}\"")

    fun updateFileCommand(name: String, offset: Long = 0L): String {
        require(UPDATE_FILE.matches(name)) { "Invalid update file name" }
        require(offset >= 0) { "Invalid update offset" }
        val range = if (offset > 0) " -r $offset-" else ""
        return request(PhoneUpdateRoutes.FILE, " -S -f$range", "name=$name", timeout = 600)
    }

    fun accountAction(url: String): String? = PhoneBackendRoute.entries.find { url == this.url(it.path) }?.accountAction

    companion object {
        private val UPDATE_FILE = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        val configured = PhoneBackendEndpoint(BuildConfig.PHONE_BACKEND_PORT)
        private val relayAlternate = PhoneBackendEndpoint(BuildConfig.RELAY_ALTERNATE_PORT)

        fun relayAction(url: String): String? = configured.accountAction(url) ?: relayAlternate.accountAction(url)
    }
}

/** Share only the choice of curl executable. Permission checks remain with each request. */
internal class PhoneBackendSelection(
    private val gateway: PcGateway,
    private val binding: (PcProfile, String) -> Binding
) {
    data class Binding(val generation: Long, val library: String?, val peer: String?, val local: String)
    data class Selected(val profile: PcProfile, val key: String, val binding: Binding, val endpoint: PhoneBackendEndpoint)
    @Volatile private var verified: Selected? = null

    fun invalidate() { verified = null }

    fun current(selected: Selected) = gateway.pairedHostKey(selected.profile) == selected.key &&
        binding(selected.profile, selected.key) == selected.binding

    fun select(profile: PcProfile, key: String, signal: CancelSignal? = null): Selected {
        val context = binding(profile,key)
        check(context.generation >= 0 && gateway.pairedHostKey(profile) == key) { "电脑连接已变化" }
        val direct = Selected(profile,key,context,PhoneBackendEndpoint.configured)
        if (profile.syncOnly) return direct // Restricted commands must match the relay exactly.
        verified?.takeIf { it.profile == profile && it.key == key && it.binding == context }?.let { return it }
        fun matches(candidate: Selected): Boolean {
            signal?.ensureActive()
            check(current(candidate)) { "电脑配对已变化" }
            val reply = try {
                JSONObject(gateway.sendToPinnedHost(profile,key,candidate.endpoint.command(PhoneBackendRoute.HEALTH),byteArrayOf(),signal))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { signal?.ensureActive(); return false }
            return reply.keys().asSequence().toSet() == setOf("protocol","library") &&
                reply.opt("protocol") == PersonalWire.PROTOCOL && reply.optString("library").isNotBlank() &&
                (context.library == null || reply.opt("library") == context.library)
        }
        val selected = if (matches(direct)) direct else {
            direct.copy(endpoint = PhoneBackendEndpoint(direct.endpoint.port, windows = true)).takeIf(::matches)
                ?: throw ApiException("SSH 主机没有返回已配对的个人库，请重新连接到正确的桌面")
        }
        signal?.ensureActive()
        check(current(selected)) { "电脑配对已变化" }
        verified = selected
        return selected
    }
}
