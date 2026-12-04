package com.mindtravel.reduction.plugin.standard.cards.format

import com.mindtravel.reduction.runtime.api.net.LoopbackHosts
import org.json.JSONObject

import java.net.URI
import java.net.URLDecoder
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

/** Interpret only actual resource attributes. Plain text is never passed to this resolver. */
object CardResourceAddress {
    private val definition = JSONObject(requireNotNull(javaClass.getResourceAsStream("card-resource-identity.json"))
        .use { it.readBytes().toString(Charsets.UTF_8) })
    private val attachmentPattern = Regex(definition.getString("attachmentId"))
    private val scheme = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):")
    private val hosts = LoopbackHosts.uriHosts + definition.getJSONArray("hosts").let { names ->
        List(names.length(), names::getString).toSet()
    }
    private val base = URI("http", LoopbackHosts.name, "/", null)

    fun isStandardAttachmentId(id: String): Boolean = attachmentPattern.matches(id)

    fun attachmentId(address: String): String? {
        val cleaned = address.trim { it.code <= 0x20 }.filterNot { it in "\t\r\n" }
        if (cleaned.startsWith("media:", ignoreCase = true))
            return decode(cleaned.substring(6))?.takeIf(attachmentPattern::matches)
        val namedScheme = scheme.find(cleaned)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        if (namedScheme != null && namedScheme !in setOf("http", "https")) return null
        // HTTP URL parsers treat backslashes as separators and schemes/hosts case-insensitively.
        val normalized = cleaned.replace('\\', '/').let {
            val tail = if (namedScheme == null) it else it.substringAfter(':')
            when {
                namedScheme == "http" && !tail.startsWith("//") -> tail
                namedScheme != null -> namedScheme + "://" + tail.trimStart('/')
                tail.startsWith("//") -> "//" + tail.trimStart('/')
                else -> tail
            }
        }
        // WHATWG resolves percent-encoded dot segments before looking at the final pathname.
        val view = normalized.replace(Regex("(?i)(?<=/)(?:\\.|%2e){1,2}(?=/|[?#]|$)")) {
            it.value.replace(Regex("(?i)%2e"), ".")
        }
        val uri = runCatching { base.resolve(URI(view)).normalize() }.getOrNull() ?: return null
        if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) return null
        val authority = (uri.rawAuthority ?: return null).substringAfterLast('@')
        val boundary = if (authority.startsWith('[')) {
            val close = authority.indexOf(']')
            if (close < 0) return null
            close + 1
        } else authority.indexOf(':').takeIf { it >= 0 } ?: authority.length
        val port = authority.substring(boundary)
        if (port.isNotEmpty() && (port[0] != ':' || port.length > 1 &&
            (port.substring(1).any { it !in '0'..'9' } || port.substring(1).toLongOrNull()?.let { it <= 65535 } != true))) return null
        val rawHost = decode(authority.substring(0, boundary)) ?: return null
        if (rawHost.isEmpty() || rawHost.any { it in "/\\?#@%" || it.code <= 0x20 }) return null
        val host = canonicalHost(rawHost)
        if (host !in hosts) return null
        val path = decode(uri.rawPath ?: return null) ?: return null
        if (!path.startsWith("/card-media/")) return null
        return path.removePrefix("/card-media/").removePrefix("file/").takeIf(attachmentPattern::matches)
    }

    private fun decode(value: String): String? = runCatching {
        URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8.name())
    }.getOrNull()

    private fun canonicalHost(value: String): String {
        val host = value.lowercase(Locale.ROOT)
        if (host.startsWith('[') && host.endsWith(']')) {
            // Numeric IPv6 literals never perform DNS; only the loopback host belongs to CARD.
            val parsed = runCatching { InetAddress.getByName(host.removeSurrounding("[", "]")) }.getOrNull()
            return if (parsed is Inet6Address && parsed.isLoopbackAddress) LoopbackHosts.bracketedIpv6 else host
        }
        val parts = host.removeSuffix(".").split('.')
        if (parts.size !in 1..4) return host
        val numbers = parts.map { part ->
            val (digits, radix) = when {
                part.startsWith("0x") -> part.substring(2) to 16
                part.length > 1 && part.startsWith('0') -> part.substring(1) to 8
                else -> part to 10
            }
            if (digits.isEmpty()) 0L else digits.toLongOrNull(radix) ?: return host
        }
        if (numbers.any { it < 0 } || numbers.dropLast(1).any { it > 255 } ||
            numbers.last() >= (1L shl (8 * (5 - parts.size)))) return host
        var ipv4 = numbers.last()
        for (index in 0 until numbers.lastIndex) ipv4 += numbers[index] shl (8 * (3 - index))
        return (3 downTo 0).joinToString(".") { ((ipv4 shr (8 * it)) and 255).toString() }
    }
}
