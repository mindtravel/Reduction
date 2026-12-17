package com.mindtravel.reduction.app.desktopcommon.host

import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.plugin.HarnessPlugin
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolPlugins
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * A desktop task harness plugin. The host supplies its ports through [PluginContext] and
 * receives the one neutral task harness the rest of the desktop talks to.
 */
interface DesktopHarnessPlugin : HarnessPlugin {
    fun create(context: PluginContext): TaskHarness
}

/**
 * Everything the desktop host hands to its main task harness. Only neutral host types cross
 * this boundary, so selecting a different harness does not change the host.
 */
class DesktopHarnessServices(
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
    val integration: IntegrationConfig,
    val toolPlugins: CompanyToolPlugins,
    val tasksChanged: () -> Unit,
    /** The desktop's one to-do tool, reusing its MemoStore so writes refresh the program card. Null when this host keeps no to-dos. */
    val memoTool: ChatTool? = null,
    /** Pending MCP confirmations in the same waiting-list shape as task questions. */
    val pendingConfirmations: () -> JSONArray = { JSONArray() },
    /** Answers one pending confirmation with allow or deny. */
    val answerConfirmation: (String, String) -> JSONObject = { _, _ ->
        JSONObject().put("ok", true).put("outcome", "handled")
    },
    /** Opens Settings at the connect accounts block or one named row; never logs in or edits settings. */
    val openSettings: (String) -> Boolean = { false },
)
