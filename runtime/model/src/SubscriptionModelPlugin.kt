package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.loading.plugin.Plugin
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import java.io.File

/**
 * One subscription-backed local assistant program. It reports its own installation, login,
 * available models and capabilities; the host never branches on a vendor id.
 */
interface SubscriptionModelPlugin : Plugin {
    override val id: String get() = provider
    override val kind: PluginKind get() = PluginKind.MODEL
    override val capabilities: Set<String> get() = setOf(provider)

    val provider: String
    val name: String
    val defaultModel: String
    val installed: Boolean
    val locked: Boolean
    val unavailable: String
    /** Local agent program id shared with local-agent-control, when the same program serves both. */
    val agent: String? get() = null
    val agentLabel: String get() = name
    val executable: File? get() = null
    /** Changes when the installed program file or its version changes. Never an account value. */
    val programKey: String get() = ""
    /** A role may keep one opened session (and its local process) until it is closed. */
    val keepsSessionAcrossTurns: Boolean get() = false
    /**
     * The program does a whole worker turn itself, with its own tools, in the ticket's folder, and
     * answers with its final message. It never calls host tools, so no role that must call one may use it.
     */
    val runsWholeTask: Boolean get() = false
    /** Binds the plugin to one workspace project and its environment switches. */
    fun bind(project: String, environment: Map<String,String> = System.getenv()): SubscriptionModelPlugin = this
    fun discover(signal: CancelSignal): DiscoveredModels
    fun validate(model: String, effort: String?)
    fun open(model: String, capabilities: ModelCapabilities): ModelSession
    /** A program that runs whole tasks needs the folder the ticket works in; others ignore it. */
    fun open(model: String, capabilities: ModelCapabilities, directory: File?): ModelSession = open(model, capabilities)
    /** With the reasoning effort [validate] accepted for this model; a program that takes none ignores it. */
    fun open(model: String, capabilities: ModelCapabilities, directory: File?, effort: String?): ModelSession =
        open(model, capabilities, directory)
    fun localAgentArguments(task: String): List<String> = emptyList()
    fun localAgentReady(executable: File): Boolean = false
    /** The signed-in plan and its usage windows, read without spending inference; null when unknown. */
    fun account(signal: CancelSignal): ModelAccount? = null
    /** Every session this program keeps on this computer, Reduction's and the person's own; null when it keeps none. */
    val sessions: AgentSessions? get() = null
}

/**
 * Stands in when no subscription program plugin is part of the assembly, as in the minimal
 * plugin set. It offers no models, so a workspace still starts and uses its API models.
 */
object NoSubscriptionModel : SubscriptionModelPlugin {
    override val provider = "subscription:none"
    override val name = ""
    override val defaultModel = ""
    override val installed = false
    override val locked = false
    override val unavailable = "没有安装订阅模型插件"
    override fun discover(signal: CancelSignal) = DiscoveredModels(available = false, reason = unavailable)
    override fun validate(model: String, effort: String?): Unit = throw IllegalArgumentException(unavailable)
    override fun open(model: String, capabilities: ModelCapabilities): ModelSession = throw IllegalStateException(unavailable)
}
