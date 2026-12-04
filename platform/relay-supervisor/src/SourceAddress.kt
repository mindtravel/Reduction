package com.mindtravel.reduction.platform.relaysupervisor

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Portable lookup for non-Windows hosts, where the configured alias is the JVM's interface
 * name. Windows exposes the adapter's friendly name instead, so [RelayMain] selects
 * [WindowsSourceAddress] there.
 */
class NetworkInterfaceSourceAddress(
    private val interfaceAlias: String,
) : SourceAddressLookup {
    override fun sourceAddress(): String? {
        val networkInterface = NetworkInterface.getByName(interfaceAlias) ?: return null
        return networkInterface.inetAddresses.toList()
            .filterIsInstance<Inet4Address>()
            .firstOrNull()
            ?.hostAddress
    }
}

/**
 * Bounds the cost of asking the platform for the preferred source address on every
 * supervisor tick. A failed or timed-out query is a normal "no address" observation and is
 * retried on the next interval. [invalidate] makes the next read query immediately, which
 * the supervisor uses right after the tunnel exits.
 */
class CachingSourceAddressLookup(
    private val query: SourceAddressLookup,
    private val clock: RelayClock,
    private val refreshMillis: Long,
) : SourceAddressLookup {
    init {
        require(refreshMillis > 0) { "refreshMillis must be a positive integer" }
    }

    private var cached: String? = null
    private var refreshedAtMillis: Long? = null

    @Synchronized
    override fun sourceAddress(): String? {
        val now = clock.nowMillis()
        val refreshedAt = refreshedAtMillis
        if (refreshedAt == null || now < refreshedAt || now - refreshedAt >= refreshMillis) {
            cached = try {
                query.sourceAddress()
            } catch (_: Exception) {
                null
            }
            refreshedAtMillis = now
        }
        return cached
    }

    @Synchronized
    override fun invalidate() {
        refreshedAtMillis = null
    }
}

/** Chooses the platform answer at runtime so `platform/relay-supervisor` stays self-contained. */
fun platformSourceAddressLookup(
    interfaceAlias: String,
    osName: String = System.getProperty("os.name").orEmpty(),
    systemRoot: String? = System.getenv("SystemRoot"),
): SourceAddressLookup = if (osName.startsWith("Windows", ignoreCase = true)) {
    WindowsSourceAddress(interfaceAlias, systemRoot)
} else {
    NetworkInterfaceSourceAddress(interfaceAlias)
}
