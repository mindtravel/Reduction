package com.mindtravel.reduction.runtime.api.workflow

import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8

/** A workspace-bound carrier for the upstream HTTP request, never a general URL proxy. */
data class WorkspacePanelRequest(
    val project: String,
    val workspaceId: String,
    val authorizationId: String,
    val request: Route
) {
    data class Route(val method: String, val path: String, val query: Map<String, String>, val body: String?)

    companion object {
        // The API applies its own smaller limits, including the configured limit for prompts.
        const val MAX_BODY_BYTES = 512 * 1024
        // JSON may escape each inner body byte as six ASCII characters.
        const val MAX_CARRIER_BYTES = MAX_BODY_BYTES * 6 + 16 * 1024

        fun parse(value: JSONObject): WorkspacePanelRequest {
            require(value.keys().asSequence().all { it in setOf("project", "workspaceId", "workspaceBinding", "method", "path", "body") }) {
                "Unknown workspace panel field"
            }
            fun string(name: String) = (value.opt(name) as? String)?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("Missing workspace panel $name")
            val method = string("method")
            require(method in setOf("GET", "POST", "PUT")) { "Unsupported workspace panel method" }
            val path = value.opt("path") as? String ?: throw IllegalArgumentException("Missing workspace panel path")
            require(path.length <= 8192 && path.none(Char::isISOControl) && '\\' !in path) { "Invalid workspace panel path" }
            val uri = URI(path)
            require(!uri.isAbsolute && uri.rawAuthority == null && uri.rawFragment == null && !path.startsWith('/')) {
                "Expected a relative workspace panel path"
            }
            require(uri.rawPath.split('/').none { part ->
                val decoded = URLDecoder.decode(part.replace("+", "%2B"), UTF_8)
                decoded.isEmpty() || decoded == "." || decoded == ".." || decoded.any { it == '\\' || it.isISOControl() }
            }) { "Invalid workspace panel path segment" }
            val query = linkedMapOf<String, String>()
            uri.rawQuery?.split('&')?.filter(String::isNotEmpty)?.forEach { parameter ->
                val key = URLDecoder.decode(parameter.substringBefore('='), UTF_8)
                val text = URLDecoder.decode(parameter.substringAfter('=', ""), UTF_8)
                // URLSearchParams.get in the original route reads the first value.
                query.putIfAbsent(key, text)
            }
            val body = if (value.has("body")) value.get("body").also { require(it is String) } as String else null
            require(body == null || body.toByteArray(UTF_8).size <= MAX_BODY_BYTES) { "Workspace panel request is too large" }
            require(method != "GET" || body == null) { "A workspace panel GET has no body" }
            return WorkspacePanelRequest(string("project"), string("workspaceId"), string("workspaceBinding"),
                Route(method, uri.rawPath, query, body))
        }
    }
}
