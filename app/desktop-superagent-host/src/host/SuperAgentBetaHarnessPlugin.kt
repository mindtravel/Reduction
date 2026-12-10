package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessPlugin
import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessServices
import com.mindtravel.reduction.app.desktopcommon.host.DesktopTaskHarness
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import java.io.File

/**
 * The beta harness keeps one runtime for the whole app behind an internal workspace. It is a
 * separate selectable plugin; the default stays [SuperAgentHarnessPlugin.ID] until the beta trial
 * passes.
 */
internal class SuperAgentBetaHarnessPlugin : DesktopHarnessPlugin {
    override val id = ID
    override val capabilities = setOf("task-harness")
    override val exclusiveGroup = "harness"
    override val ownsConversation = true

    /** The owner built by [create]; chat turns start only after the harness has run. */
    @Volatile private var conversationOwner: DesktopSuperAgent? = null
    @Volatile private var conversationHost: BetaConversationHost? = null

    override fun create(context: PluginContext): DesktopTaskHarness {
        val services = context.require(DesktopHarnessServices::class.java)
        val beta = DesktopBetaWorkspace(services.data)
        val tools = SuperAgentTools(services.integration, services.toolPlugins, services.savedSettings)
        val conversationHost = BetaConversationHost(services.conversation)
        this.conversationHost = conversationHost
        val superAgent = DesktopSuperAgent(
            services.data, services.config, services.savedSettings, services.settingsLock,
            services.originals, services.personalCards, services.privacy, services.gateway,
            services.cardSources, services.diagnostics, services.conversation, services.history,
            services.peer, services.warning, services.platform,
            researchSettings = tools.researchSettings,
            registerNativeTools = tools::registerNativeTools,
            tasksChanged = services.tasksChanged,
            builtinWorkspace = beta,
            stateDirectories = { beta.stateDirectory },
            wrapTools = ::betaHarnessTools,
            masterPrompt = conversationHost::prompt,
            standing = conversationHost.relay,
        )
        conversationOwner = superAgent
        return conversationHost.harness(desktopSuperAgentHarness(
            File(beta.stateDirectory, "assistant-questions.sqlite3"),
            activePhone = { services.peer.current() },
            receiveAnswer = { message, note, deliveryId, session ->
                services.conversation().submit(message, note, emptyList(), trace = session,
                    deliveryId = deliveryId, privateRouting = true)
            },
        ) { superAgent })
    }

    override fun conversation(): ChatEngine {
        val owner = requireNotNull(conversationOwner) { "beta harness has not started" }
        val host = requireNotNull(conversationHost) { "beta harness has not started" }
        return host.engine {
            val runtime = owner.runtimeFor(DesktopBetaWorkspace.ID)
            host.relay.attach(runtime.masterId, runtime.sessions, runtime.inbox, runtime.lifetime)
            BetaConversationRuntime(runtime.masterId, runtime.sessions, runtime,
                owner.conversationProblem(runtime))
        }
    }

    companion object {
        const val ID = "superagent-beta"
    }
}
