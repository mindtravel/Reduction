package com.mindtravel.reduction.runtime.api.net

import java.util.Properties

/** Literal protocol names trusted as loopback even when a user changes their configured endpoint. */
object LoopbackHosts {
    private val names = Properties().apply {
        requireNotNull(LoopbackHosts::class.java.getResourceAsStream("/network/loopback-hosts.properties")).use(::load)
    }
    val name: String = names.getProperty("name") ?: error("Missing loopback DNS name")
    private val ipv4 = names.getProperty("ipv4") ?: error("Missing IPv4 loopback address")
    private val ipv6 = names.getProperty("ipv6") ?: error("Missing IPv6 loopback address")
    val bracketedIpv6 = "[$ipv6]"
    val plain = setOf(name, ipv4, ipv6)
    val uriHosts = setOf(name, ipv4, bracketedIpv6)
}
