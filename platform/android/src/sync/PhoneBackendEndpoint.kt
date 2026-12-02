package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.BuildConfig

/** Direct SSH pairing is local to the paired desktop and has no account relay action. */
internal enum class PhoneBackendRoute(val path: String, val accountAction: String? = null) {
    HEALTH("personal/health", "health"),
    PAIR("personal/pair"),
    JOIN("personal/join", "join"),
    EXCHANGE("personal/exchange", "exchange"),
    PARTS("personal/parts", "parts"),
    CONTROL("control/exchange", "control")
}

internal class PhoneBackendEndpoint(val port: Int, windows: Boolean = false) {
    init {
        require(port in 1..65535) { "Invalid paired backend port" }
    }

    private val base = "http://${BuildConfig.PHONE_BACKEND_HOST}:$port/"
    private val curl = if (windows) BuildConfig.REMOTE_WINDOWS_CURL else BuildConfig.REMOTE_POSIX_CURL

    fun command(route: PhoneBackendRoute): String {
        val body = if (route == PhoneBackendRoute.HEALTH) "" else " -H 'Content-Type: application/json' --data-binary @-"
        return "$curl -s -m 60 --noproxy '*' -H 'X-Reduction: 1'$body $base${route.path}"
    }

    fun accountAction(url: String): String? = PhoneBackendRoute.entries.find { url == base + it.path }?.accountAction

    companion object {
        val configured = PhoneBackendEndpoint(BuildConfig.PHONE_BACKEND_PORT)
        private val relayAlternate = PhoneBackendEndpoint(BuildConfig.RELAY_ALTERNATE_PORT)

        fun relayAction(url: String): String? = configured.accountAction(url) ?: relayAlternate.accountAction(url)
    }
}
