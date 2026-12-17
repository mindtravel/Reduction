package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import com.mindtravel.reduction.app.desktopsuperagent.work.WorkspaceResearchSettings
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.host.ToolTask
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import java.io.File

/** Saved settings and the device and settings gates every host operation passes through. */
internal class DesktopHostAuthority(
    /** Current saved settings; a pure read. */
    val savedSettings: () -> AppSettings,
    /** The lock settings changes and delivery share; guards mutations, holds no state of its own. */
    val settingsLock: Any,
    /** The paired device authority checked before settings work; a pure gateway to the device gate. */
    val peer: DesktopPeerAuthority,
)

/** The models this harness calls and the one conversation relay it answers through. */
internal class DesktopHostConversations(
    /** Opens model sessions for the master and workers; calls the provider. */
    val gateway: ChatGateway,
    /** The one standing relay the beta harness writes answers and host notices through (side effect). */
    val standing: BetaConversationRelay,
)

/** The person's library, cards and application paths this desktop reads and writes. */
internal class DesktopHostStorage(
    /** Application data directory; created and written by the host. */
    val data: File,
    /** Application config directory; read for protected roots. */
    val config: File,
    /** The one personal library originals and messages live in; transactional reads and writes. */
    val originals: PersonalStore,
    /** The person's card library; reads and writes. */
    val personalCards: CardRepository,
    /** Card export privacy rules; a pure policy. */
    val privacy: PublicCardPrivacy,
    /** Card sources mounted into tools. */
    val cardSources: CardSources,
)

/** Where host diagnostics and user-facing warnings go. */
internal class DesktopHostDiagnostics(
    /** Opens spans and reads trace data; writes the diagnostic log (side effect). */
    val log: DiagnosticLog,
    /** Reports a user-facing failure; schedules UI text (side effect). */
    val warning: (String) -> Unit,
)

/** The platform and research settings this desktop runs on. */
internal class DesktopHostExecution(
    /** The host OS/platform boundary; pure reads plus explicit open actions. */
    val platform: CompanyPlatform,
    /** Optional research settings handed to the tool factory; a pure value. */
    val researchSettings: WorkspaceResearchSettings? = null,
)

/** Extra tools and notifications the desktop contributes to the harness. */
internal class DesktopHostTools(
    /** Registers business tools on every new catalog (side effect). */
    val registerNativeTools: (CompanyToolCatalog, CancelSignal, ToolTask?) -> Unit = { _, _, _ -> },
    /** Tells the desktop that tickets changed; schedules a UI refresh (side effect). */
    val tasksChanged: () -> Unit = {},
    /** The desk's one shared to-do tool handed to workers, if any; a pure value. */
    val memoTool: ChatTool? = null,
    val mcpGroups: () -> Set<String> = { emptySet() },
    val toolGroupsIn: (String) -> Set<String> = { emptySet() },
    val closeTask: (CancelSignal) -> Unit = {},
    /** Pending MCP confirmations in the same waiting-list shape as task questions. */
    val pendingConfirmations: () -> org.json.JSONArray = { org.json.JSONArray() },
    /** Answers one pending confirmation with allow or deny. */
    val answerConfirmation: (String, String) -> org.json.JSONObject = { _, _ ->
        org.json.JSONObject().put("ok", true).put("outcome", "handled")
    },
    /** Opens Settings at the connect accounts block or one named row; never logs in or edits settings. */
    val openSettings: (String) -> Boolean = { false },
)
