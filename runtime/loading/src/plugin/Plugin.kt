package com.mindtravel.reduction.runtime.loading.plugin

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.ChatTool

/** The kinds a plugin directory can be: `plugin/<kind>/<id>`. */
enum class PluginKind { HARNESS, MODEL, TOOL, DEVICE, SKIN, STANDARD }

/**
 * One installable unit. Its [id] is the directory name under `plugin/<kind>/`, and the host
 * knows it only through this contract and the kind-specific interface below.
 *
 * A plugin registers itself by naming its class in
 * `resources/META-INF/services/com.mindtravel.reduction.runtime.loading.plugin.Plugin`.
 */
interface Plugin {
    val id: String
    val kind: PluginKind
}

/** What a host hands to a plugin when it asks for its contribution. */
class PluginContext(
    /** Cancelled when the turn or task this contribution belongs to is abandoned. */
    val cancellation: CancelSignal,
    private val services: Map<Class<*>, Any> = emptyMap(),
) {
    /** A host service the plugin needs, or null when this host does not offer it. */
    fun <T : Any> find(type: Class<T>): T? = type.cast(services[type])

    /** A host service the plugin cannot work without. */
    fun <T : Any> require(type: Class<T>): T =
        find(type) ?: throw PluginUnavailable("This host does not provide " + type.simpleName)
}

/** Thrown when a plugin cannot contribute on this host. The host lists it as unavailable and continues. */
class PluginUnavailable(message: String) : RuntimeException(message)

/** A plugin that contributes tools the model can call. */
interface ToolPlugin : Plugin {
    override val kind: PluginKind get() = PluginKind.TOOL

    /** Tools for one use. Each call returns fresh instances bound to [context]. */
    fun tools(context: PluginContext): List<ChatTool>
}
