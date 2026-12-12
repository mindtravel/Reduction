package com.mindtravel.reduction.plugin.standard.cards.format

import org.json.JSONObject
import org.jsoup.nodes.Element
import java.security.MessageDigest

/** One capability declaration for native component operations and the generated browser adapter. */
object CardComponentCapabilities {
    private val declaration = requireNotNull(javaClass.getResourceAsStream("component-capabilities.json")).use { it.readBytes() }
    val declarationSha256: String = MessageDigest.getInstance("SHA-256").digest(declaration)
        .joinToString("") { "%02x".format(it) }
    private val definition = JSONObject(declaration.toString(Charsets.UTF_8))
    private val capabilities = definition.getJSONArray("capabilities").let { names ->
        List(names.length(), names::getString).toSet()
    }
    private val entries = definition.getJSONArray("components").let { rows ->
        require(definition.getInt("schema") == 1)
        List(rows.length(), rows::getJSONObject).also { items ->
            require(items.map { it.getString("id") }.distinct().size == items.size)
            require(items.all { item -> item.getString("selector").isNotBlank() && capabilities.all { item.get(it) is Boolean } })
        }
    }
    val privacyContainers: String = definition.getString("privacyContainers")
    val directoryBoundary: String = definition.getString("directoryBoundary")
    val movementBlockedAncestors: String = definition.getString("movementBlockedAncestors")

    fun selector(capability: String): String {
        require(capability in capabilities) { "未知组件能力：$capability" }
        return entries.filter { it.getBoolean(capability) }.joinToString(",") { it.getString("selector") }
    }

    fun supports(element: Element, capability: String): Boolean = element.`is`(selector(capability))

    fun flags(element: Element): JSONObject = JSONObject().apply {
        capabilities.forEach { put(it, supports(element, it)) }
    }
}
