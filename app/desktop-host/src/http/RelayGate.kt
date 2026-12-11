package com.mindtravel.reduction.app.desktophost.http

import com.sun.net.httpserver.HttpExchange

/**
 * The entry for requests forwarded by the server's tunnel. A request must carry the paired
 * phone's credential before it reaches the same business handler the local loopback uses.
 * The bootstrap JOIN is the one exception: the connection-code key authenticates it.
 */
internal class RelayGate(
    private val authorize: (String?) -> Boolean,
    private val deliver: (HttpExchange, Int) -> Unit,
) {
    fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.rawPath
        if (path !in PATHS) return replyJson(exchange, 404, "{}")
        if (path != JOIN && !authorize(exchange.requestHeaders.getFirst("Authorization"))) {
            exchange.responseHeaders.set("WWW-Authenticate", "Bearer realm=\"Reduction relay\"")
            return replyJson(exchange, 401, """{"error":"not_paired"}""")
        }
        deliver(exchange, exchange.localAddress.port)
    }

    companion object {
        private const val JOIN = "/personal/join"
        val PATHS = setOf("/personal/health", JOIN, "/personal/exchange", "/personal/parts",
            "/control/exchange", "/update/manifest", "/update/file")
    }
}
