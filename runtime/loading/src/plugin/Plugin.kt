package com.mindtravel.reduction.runtime.loading.plugin

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.ChatTool

/** The kinds a plugin directory can be: `plugin/<kind>/<id>`. */
enum class PluginKind { HARNESS, MODEL, TOOL, DEVICE, SKILL, SKIN, STANDARD }

/** What a plugin says about itself before it is used. The host builds the front-end catalogue from this. */
data class PluginMetadata(
    val id: String,
    val kind: PluginKind,
    val capabilities: Set<String> = emptySet(),
    val tools: List<String> = emptyList(),
    val defaultEnabled: Boolean = true,
    val exclusiveGroup: String? = null,
)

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

    /** Stable names the host checks instead of hard-coding tool or plugin ids. */
    val capabilities: Set<String> get() = emptySet()

    /** Tools this plugin contributes, declared before a [PluginContext] is available. */
    val tools: List<String> get() = emptyList()

    /** Whether this plugin is on unless the user turns it off. */
    val defaultEnabled: Boolean get() = true

    /** Plugins sharing a non-null group are mutually exclusive. */
    val exclusiveGroup: String? get() = null

    fun metadata(): PluginMetadata = PluginMetadata(id, kind, capabilities, tools, defaultEnabled, exclusiveGroup)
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

/** A model vendor. The full session contract lives in `runtime:model`. */
interface ModelPlugin : Plugin {
    override val kind: PluginKind get() = PluginKind.MODEL
}

/** A device capability. Plugins may contribute model-callable tools through [tools]. */
interface DevicePlugin : Plugin {
    override val kind: PluginKind get() = PluginKind.DEVICE

    fun tools(context: PluginContext): List<ChatTool> = emptyList()

    /** Whether repeated calls with the same arguments are safe for [tool]. */
    fun repeatable(tool: String): Boolean = false
}

/** A harness contributes a task engine or a side engine. */
interface HarnessPlugin : Plugin {
    override val kind: PluginKind get() = PluginKind.HARNESS
}

/** Prompt and skill data. */
interface SkillPlugin : Plugin {
    override val kind: PluginKind get() = PluginKind.SKILL
}

/** Appearance data. */
interface SkinPlugin : Plugin {
    override val kind: PluginKind get() = PluginKind.SKIN
}

/** A standard component: chat, cards, settings, tasks or voice. */
interface StandardPlugin : Plugin {
    override val kind: PluginKind get() = PluginKind.STANDARD
}
