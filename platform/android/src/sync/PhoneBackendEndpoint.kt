package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.BuildConfig

/** Direct SSH pairing is local to the paired desktop, or one relay action on the paired server. */
internal enum class PhoneBackendRoute(val path: String, val relayAction: String? = null) {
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

    fun updateManifestCommand(): String =
        "$curl -sS -m 60 --noproxy '*' -H 'X-Reduction: 1' -w '\\n%{http_code}' $base/update/manifest"

    fun updateFileCommand(name: String, offset: Long = 0L): String {
        require(UPDATE_FILE.matches(name)) { "Invalid update file name" }
        require(offset >= 0) { "Invalid update offset" }
        val range = if (offset > 0) " -r $offset-" else ""
        return "$curl -sS -f -m 600 --noproxy '*' -H 'X-Reduction: 1'$range $base/update/file?name=$name"
    }

    fun relayAction(url: String): String? = PhoneBackendRoute.entries.find { url == base + it.path }?.relayAction

    companion object {
        private val UPDATE_FILE = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        private val UPDATE_NAME_ARG = Regex("[?&]name=([^&\\s]+)")
        private val UPDATE_OFFSET_ARG = Regex(" -r (\\d+)-")
        val configured = PhoneBackendEndpoint(BuildConfig.PHONE_BACKEND_PORT)
        private val relayAlternate = PhoneBackendEndpoint(BuildConfig.RELAY_ALTERNATE_PORT)

        fun relayAction(url: String): String? = configured.relayAction(url) ?: relayAlternate.relayAction(url)

        /** A relay does not run curl, so these read the paired-desktop command directly. */
        fun isUpdateManifest(command: String): Boolean = command.trimEnd().endsWith("/update/manifest")

        fun updateFileName(command: String): String? {
            if (!command.contains("/update/file?")) return null
            return UPDATE_NAME_ARG.find(command)?.groupValues?.get(1)
                ?.takeIf(UPDATE_FILE::matches)
        }

        fun updateFileOffset(command: String): Long =
            UPDATE_OFFSET_ARG.find(command)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
    }
}
