package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessPlugin
import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessServices
import com.mindtravel.reduction.app.desktopcommon.host.DesktopTaskHarness
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import java.io.File

/** Registered in META-INF/services so the desktop host builds the task harness without naming it. */
internal class SuperAgentHarnessPlugin : DesktopHarnessPlugin {
    override val id = ID
    override val capabilities = setOf("task-harness")
    override val exclusiveGroup = "harness"

    override fun create(context: PluginContext): DesktopTaskHarness {
        val services = context.require(DesktopHarnessServices::class.java)
        val tools = SuperAgentTools(services.integration, services.toolPlugins, services.savedSettings)
        val superAgent = DesktopSuperAgent(
            services.data, services.config, services.savedSettings, services.settingsLock,
            services.originals, services.personalCards, services.privacy, services.gateway,
            services.cardSources, services.diagnostics, services.conversation, services.history,
            services.peer, services.warning, services.platform,
            researchSettings = tools.researchSettings,
            registerNativeTools = tools::registerNativeTools,
            tasksChanged = services.tasksChanged,
            memoTool = services.memoTool,
        )
        return desktopSuperAgentHarness(
            File(services.data, "native-runtime/assistant-questions.sqlite3"),
            activePhone = { services.peer.current() },
            receiveAnswer = { message, note, deliveryId, session ->
                services.conversation().submit(message, note, emptyList(), trace = session,
                    deliveryId = deliveryId, privateRouting = true)
            },
        ) { superAgent }
    }

    companion object {
        const val ID = "superagent"
    }
}
