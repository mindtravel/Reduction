package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessPlugin
import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessServices
import com.mindtravel.reduction.app.desktopcommon.host.DesktopTaskHarness
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext

/**
 * The one desktop task harness: it keeps one runtime for the whole app behind an internal
 * workspace. The plugin itself is a stateless factory: every running desktop gets its own owner,
 * host and conversation engine from [create].
 */
internal class SuperAgentBetaHarnessPlugin : DesktopHarnessPlugin {
    override val id = ID
    override val capabilities = setOf("task-harness")
    override val exclusiveGroup = "harness"

    override fun create(context: PluginContext): DesktopTaskHarness {
        val services = context.require(DesktopHarnessServices::class.java)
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
            standing = conversationHost.relay,
            memoTool = services.memoTool,
        )
        val harness = conversationHost.harness(desktopSuperAgentHarness { superAgent })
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
