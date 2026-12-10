package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopSuperAgent

import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopPeerAuthority

import com.mindtravel.reduction.app.desktopsuperagent.work.WorkspaceResearchSettings
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.plugin.HarnessPlugin
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.data.storage.library.PersonalStore
import java.io.File

/** The main task engine this desktop contributes. The host supplies its ports through [PluginContext]. */
internal interface SuperAgentHarnessPluginContract : HarnessPlugin {
    fun create(context: PluginContext): DesktopSuperAgent
}

/** Registered in META-INF/services so the desktop host builds SuperAgent without naming its class. */
internal class SuperAgentHarnessPlugin : SuperAgentHarnessPluginContract {
    override val id = ID
    override val capabilities = setOf("task-harness")
    override val exclusiveGroup = "harness"

    override fun create(context: PluginContext): DesktopSuperAgent {
        val services = context.require(SuperAgentHarnessServices::class.java)
        return DesktopSuperAgent(
            services.data, services.config, services.savedSettings, services.settingsLock,
            services.originals, services.personalCards, services.privacy, services.gateway,
            services.cardSources, services.diagnostics, services.conversation, services.history,
            services.peer, services.warning, services.platform,
            researchSettings = services.researchSettings,
            registerNativeTools = services.registerNativeTools,
            tasksChanged = services.tasksChanged,
        )
    }

    companion object {
        const val ID = "superagent"
    }
}

/** Everything the desktop host hands to its main task harness. Only contract instances cross this boundary. */
internal class SuperAgentHarnessServices(
    val data: File,
    val config: File,
    val savedSettings: () -> AppSettings,
    val settingsLock: Any,
    val originals: PersonalStore,
    val personalCards: CardRepository,
    val privacy: PublicCardPrivacy,
    val gateway: ChatGateway,
    val cardSources: CardSources,
    val diagnostics: DiagnosticLog,
    val conversation: () -> Conversation,
    val history: () -> HistoryRepository,
    val peer: DesktopPeerAuthority,
    val warning: (String) -> Unit,
    val platform: CompanyPlatform,
    val researchSettings: WorkspaceResearchSettings?,
    val registerNativeTools: (CompanyToolCatalog, CancelSignal) -> Unit,
    val tasksChanged: () -> Unit,
)
