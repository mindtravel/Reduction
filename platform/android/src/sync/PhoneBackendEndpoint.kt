package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.BuildConfig
import com.mindtravel.reduction.runtime.api.pc.PhoneUpdateRoutes
import java.net.URI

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
