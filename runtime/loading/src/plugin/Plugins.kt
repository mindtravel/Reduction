package com.mindtravel.reduction.runtime.loading.plugin

import java.util.ServiceLoader

/** The plugins present on a host's classpath, discovered once and addressed by kind and id. */
class Plugins(installed: Iterable<Plugin>) {
    private val byKey: Map<Pair<PluginKind, String>, Plugin>

    init {
        val entries = LinkedHashMap<Pair<PluginKind, String>, Plugin>()
        for (plugin in installed) {
            require(ID.matches(plugin.id)) { "Invalid plugin id: " + plugin.id }
            val key = plugin.kind to plugin.id
            require(entries.put(key, plugin) == null) {
                "Duplicate plugin: " + plugin.kind.name.lowercase() + "/" + plugin.id
            }
        }
        byKey = entries
    }

    val all: List<Plugin> get() = byKey.values.toList()

    fun <T : Plugin> of(type: Class<T>): List<T> = byKey.values.filterIsInstance(type)

    fun find(kind: PluginKind, id: String): Plugin? = byKey[kind to id]

    companion object {
        private val ID = Regex("[a-z][a-z0-9_-]{0,63}")

        /** Every plugin registered under META-INF/services on [loader]'s classpath. */
        fun discover(loader: ClassLoader): Plugins = Plugins(ServiceLoader.load(Plugin::class.java, loader))
    }
}
