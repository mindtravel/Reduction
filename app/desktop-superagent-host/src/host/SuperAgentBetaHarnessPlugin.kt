package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessPlugin
import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessServices
import com.mindtravel.reduction.app.desktopcommon.host.DesktopTaskHarness
import com.mindtravel.reduction.app.desktopsuperagent.superagent.LegacySessionMigration
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SessionStore
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext

/**
 * The beta harness keeps one runtime for the whole app behind an internal workspace. It is a
 * separate selectable plugin; the default stays [SuperAgentHarnessPlugin.ID] until the beta trial
 * passes. The plugin itself is a stateless factory: every running desktop gets its own owner, host
 * and conversation engine from [create].
 */
internal class SuperAgentBetaHarnessPlugin : DesktopHarnessPlugin {
    override val id = ID
    override val capabilities = setOf("task-harness")
    override val exclusiveGroup = "harness"
    override val ownsConversation = true

    override fun create(context: PluginContext): DesktopTaskHarness {
        val services = context.require(DesktopHarnessServices::class.java)
        LegacySessionMigration.migrate(services.data)
        val beta = DesktopBetaWorkspace(services.data)
        val tools = SuperAgentTools(services.integration, services.toolPlugins, services.savedSettings)
        val conversationHost = BetaConversationHost(services.conversation, diagnostics = services.diagnostics)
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
            workerPromptSuffix = ModelText.text("harness/superagent-beta/worker/delivery"),
            standing = conversationHost.relay,
            memoTool = services.memoTool,
        )
        val harness = conversationHost.harness(desktopSuperAgentHarness(
            SessionStore.file(services.data),
            activePhone = { services.peer.current() },
            receiveAnswer = { message, note, deliveryId, session ->
                services.conversation().submit(message, note, emptyList(), trace = session,
                    deliveryId = deliveryId, privateRouting = true)
            },
            sessionLog = true,
        ) { superAgent })
        return object : DesktopTaskHarness by harness {
            override fun conversation(): ChatEngine = conversationHost.engine {
                val runtime = superAgent.runtimeFor(DesktopBetaWorkspace.ID)
                conversationHost.relay.attach(runtime.masterId, runtime.sessions, runtime.inbox, runtime.lifetime)
                BetaConversationRuntime(runtime.masterId, runtime.sessions, runtime,
                    superAgent.conversationProblem(runtime))
            }

            override fun close() {
                runCatching { harness.close() }
                conversationHost.relay.close()
            }
        }
    }

    companion object {
        const val ID = "superagent-beta"
    }
}
