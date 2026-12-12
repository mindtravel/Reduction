package com.mindtravel.reduction.platform.relaysupervisor

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Timings read from `public-sync.json`. The defaults are the timings the PowerShell
 * supervisor used before this module existed.
 */
data class RelaySettings(
    val pollMillis: Long = DEFAULT_POLL_MILLIS,
    val restartBackoffMillis: Long = DEFAULT_RESTART_BACKOFF_MILLIS,
    val stopTimeoutMillis: Long = DEFAULT_STOP_TIMEOUT_MILLIS,
    val drainTimeoutMillis: Long = DEFAULT_DRAIN_TIMEOUT_MILLIS,
    val signalPollMillis: Long = DEFAULT_SIGNAL_POLL_MILLIS,
    val sourceAddressRefreshMillis: Long = DEFAULT_SOURCE_ADDRESS_REFRESH_MILLIS,
) {
    init {
        require(pollMillis > 0) { "pollMillis must be a positive integer" }
        require(restartBackoffMillis >= 0) { "restartBackoffMillis must be zero or positive" }
        require(stopTimeoutMillis >= 0) { "stopTimeoutMillis must be zero or positive" }
        require(drainTimeoutMillis >= 0) { "drainTimeoutMillis must be zero or positive" }
        require(signalPollMillis > 0) { "signalPollMillis must be a positive integer" }
        require(sourceAddressRefreshMillis > 0) { "sourceAddressRefreshMillis must be a positive integer" }
    }

    companion object {
        const val DEFAULT_POLL_MILLIS = 1_000L
        const val DEFAULT_RESTART_BACKOFF_MILLIS = 1_000L
        const val DEFAULT_STOP_TIMEOUT_MILLIS = 75_000L
        const val DEFAULT_DRAIN_TIMEOUT_MILLIS = 68_000L
        const val DEFAULT_SIGNAL_POLL_MILLIS = 100L
        const val DEFAULT_SOURCE_ADDRESS_REFRESH_MILLIS = 5_000L

        private val CONFIG_KEYS = setOf(
            "Host",
            "Port",
            "LocalPort",
            "BackendPort",
            "InterfaceAlias",
            "IdentityFile",
            "TokenFile",
            "KnownHostsFile",
            "pollMillis",
            "restartBackoffMillis",
            "stopTimeoutMillis",
            "drainTimeoutMillis",
            "signalPollMillis",
            "sourceAddressRefreshMillis",
        )

        fun fromFile(file: Path): RelaySettings =
            fromJson(JSONObject(Files.readString(file, StandardCharsets.UTF_8)))

        /**
         * Timing keys are read from `public-sync.json`; the connection keys are recognised
         * so the same file can also feed [RelayServiceConfig]. Anything else is a typo or an
         * unsupported setting and fails instead of being silently ignored.
         */
        fun fromJson(value: JSONObject): RelaySettings {
            val unknown = value.keys().asSequence().filterNot(CONFIG_KEYS::contains).toList()
            require(unknown.isEmpty()) {
                "Unknown public-sync.json setting${if (unknown.size == 1) "" else "s"}: ${unknown.joinToString()}"
            }
            return RelaySettings(
                pollMillis = millis(value, "pollMillis", DEFAULT_POLL_MILLIS, minimum = 1),
                restartBackoffMillis = millis(
                    value,
                    "restartBackoffMillis",
                    DEFAULT_RESTART_BACKOFF_MILLIS,
                    minimum = 0,
                ),
                stopTimeoutMillis = millis(
                    value,
                    "stopTimeoutMillis",
                    DEFAULT_STOP_TIMEOUT_MILLIS,
                    minimum = 0,
                ),
                drainTimeoutMillis = millis(
                    value,
                    "drainTimeoutMillis",
                    DEFAULT_DRAIN_TIMEOUT_MILLIS,
                    minimum = 0,
                ),
                signalPollMillis = millis(
                    value,
                    "signalPollMillis",
                    DEFAULT_SIGNAL_POLL_MILLIS,
                    minimum = 1,
                ),
                sourceAddressRefreshMillis = millis(
                    value,
                    "sourceAddressRefreshMillis",
                    DEFAULT_SOURCE_ADDRESS_REFRESH_MILLIS,
                    minimum = 1,
                ),
            )
        }

        private fun millis(value: JSONObject, key: String, fallback: Long, minimum: Long): Long {
            if (!value.has(key) || value.isNull(key)) return fallback
            val number = value.get(key)
            if (number !is Number) {
                throw IllegalArgumentException("Invalid $key in public-sync.json: expected integer milliseconds")
            }
            val milliseconds = number.toDouble()
            if (!milliseconds.isFinite() || milliseconds % 1.0 != 0.0 || milliseconds < minimum) {
                throw IllegalArgumentException(
                    "Invalid $key in public-sync.json: expected integer milliseconds greater than or equal to $minimum",
                )
            }
            return milliseconds.toLong()
        }
    }
}

/** Connection settings the real process launcher needs; timing keys remain in [settings]. */
data class RelayServiceConfig(
    val settings: RelaySettings,
    val host: String,
    val port: Int,
    val localPort: Int,
    val backendPort: Int,
    val interfaceAlias: String,
    val identityFile: String,
    val tokenFile: String,
    val knownHostsFile: String,
) {
    companion object {
        fun fromFile(file: Path): RelayServiceConfig =
            fromJson(JSONObject(Files.readString(file, StandardCharsets.UTF_8)))

        fun fromJson(value: JSONObject): RelayServiceConfig {
            val config = RelayServiceConfig(
                settings = RelaySettings.fromJson(value),
                host = requiredString(value, "Host"),
                port = port(value, "Port"),
                localPort = port(value, "LocalPort"),
                backendPort = port(value, "BackendPort"),
                interfaceAlias = requiredString(value, "InterfaceAlias"),
                identityFile = requiredString(value, "IdentityFile"),
                tokenFile = requiredString(value, "TokenFile"),
                knownHostsFile = requiredString(value, "KnownHostsFile"),
            )
            require(config.localPort != config.backendPort) {
                "Invalid public-sync.json: LocalPort and BackendPort must differ"
            }
            return config
        }

        private fun requiredString(value: JSONObject, key: String): String {
            if (!value.has(key) || value.isNull(key)) {
                throw IllegalArgumentException("Missing $key in public-sync.json")
            }
            val text = value.get(key).toString()
            if (text.isBlank()) throw IllegalArgumentException("Invalid $key in public-sync.json")
            return text
        }

        private fun port(value: JSONObject, key: String): Int {
            if (!value.has(key) || value.isNull(key)) {
                throw IllegalArgumentException("Missing $key in public-sync.json")
            }
            val number = value.get(key)
            if (number !is Number) throw IllegalArgumentException("Invalid $key in public-sync.json")
            val port = number.toInt()
            if (port < 1 || port > 65_535) throw IllegalArgumentException("Invalid $key in public-sync.json")
            return port
        }
    }
}
