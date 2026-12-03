package com.mindtravel.reduction.runtime.loading.plugin

import org.json.JSONArray
import org.json.JSONObject
import java.util.ServiceLoader

/**
 * The one place a host loads plugin classes from its classpath. Everything else asks this object
 * by kind and id; only this file calls [ServiceLoader.load] for the plugin contract.
 */
class PluginHost internal constructor(
    val plugins: Plugins,
    private val loader: ClassLoader,
) {
    val all: List<Plugin> get() = plugins.all

    fun <T : Plugin> all(type: Class<T>): List<T> = plugins.of(type)

    fun find(kind: PluginKind, id: String): Plugin? = plugins.find(kind, id)

    fun require(kind: PluginKind, id: String): Plugin =
        find(kind, id) ?: throw PluginUnavailable("Plugin not installed: " + kind.name.lowercase() + "/" + id)

    /** The installed plugin with the kind and id, bound to the host services in [context]. */
    fun create(kind: PluginKind, id: String, context: PluginContext): Plugin = require(kind, id)

    /** The installed plugin checked against the kind-specific contract the caller needs. */
    fun <T : Plugin> create(kind: PluginKind, id: String, context: PluginContext, type: Class<T>): T =
        type.cast(create(kind, id, context))

    fun metadata(): List<PluginMetadata> = all.map(Plugin::metadata)

    fun metadata(kind: PluginKind): List<PluginMetadata> = all.filter { it.kind == kind }.map(Plugin::metadata)

    /**
     * The front-end catalogue for [name], keeping the existing JSON shape. The packaged file supplies
     * presentation text (name, mark, description); the installed plugins supply the facts the host
     * owns (tools, capabilities, mutual exclusion). A host without a packaged catalogue gets one
     * assembled from plugin metadata alone.
     */
    fun catalog(name: String): String? {
        val base = loader.getResourceAsStream("plugins/$name-catalog.json")
            ?.use { String(it.readBytes(), Charsets.UTF_8) }
        val kind = CATALOG_KINDS[name]
        val installed = if (kind == null) emptyList() else all.filter { it.kind == kind }
        if (base == null && installed.isEmpty()) return null
        val array = if (base == null) JSONArray() else JSONArray(base)
        val byId = (0 until array.length()).associate { array.getJSONObject(it).optString("id") to array.getJSONObject(it) }
        for (plugin in installed) {
            val item = byId[plugin.id]
            if (item != null) {
                if (plugin.tools.isNotEmpty()) item.put("tools", JSONArray(plugin.tools))
                if (plugin.capabilities.isNotEmpty()) item.put("capabilities", JSONArray(plugin.capabilities.sorted()))
                plugin.exclusiveGroup?.let { item.put("exclusiveGroup", it) }
                if (!plugin.defaultEnabled && !item.optBoolean("builtIn")) item.put("optIn", true)
            } else if (base == null) {
                array.put(JSONObject().put("id", plugin.id).put("kind", plugin.kind.name.lowercase())
                    .put("capabilities", JSONArray(plugin.capabilities.sorted()))
                    .put("tools", JSONArray(plugin.tools))
                    .put("default", plugin.defaultEnabled)
                    .apply { plugin.exclusiveGroup?.let { put("exclusiveGroup", it) } })
            }
        }
        return array.toString()
    }

    /** Host services such as the selected platform are discovery-only; they never become plugins. */
    fun <T : Any> services(type: Class<T>): List<T> = ServiceLoader.load(type, loader).toList()

    companion object {
        private val CATALOG_KINDS = mapOf(
            "harness" to PluginKind.HARNESS,
            "model" to PluginKind.MODEL,
            "tool" to PluginKind.TOOL,
            "device" to PluginKind.DEVICE,
            "skill" to PluginKind.SKILL,
            "skin" to PluginKind.SKIN,
            "standard" to PluginKind.STANDARD,
        )

        @Volatile private var shared: PluginHost? = null

        internal fun of(loader: ClassLoader): PluginHost =
            PluginHost(Plugins(ServiceLoader.load(Plugin::class.java, loader)), loader)

        fun shared(): PluginHost = shared ?: synchronized(this) {
            shared ?: of(PluginHost::class.java.classLoader).also { shared = it }
        }
    }
}
