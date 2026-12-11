package com.mindtravel.reduction.app.desktopcommon.host

import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.chat.conversation.AssistantTurnCapabilities
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.audio.Cue
import com.mindtravel.reduction.runtime.api.audio.SpeechController
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.workflow.ConversationDeliveryProtocol
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.model.ChatGateway
import kotlinx.coroutines.CoroutineScope
import org.json.JSONObject
import java.io.File

/**
 * The one chain every desktop caller assembles: the selected harness plugin and its task harness,
 * the chat controller that routes each turn to that harness, and the conversation in front of it.
 *
 * The product, the delivery benchmark and the desktop entry tests call this with the same inputs,
 * so a change to the default harness or the answer path reaches all of them at once.
 */
class ConversationAssembly(
    private val harnessId: String,
    data: File,
    private val settings: SettingsGateway,
    private val history: HistoryRepository,
    cards: CardRepository,
    prompts: PromptCatalog,
    private val gateway: ChatGateway,
    emitter: EventSink,
    speech: SpeechController,
    say: (Cue) -> Unit,
    scope: CoroutineScope,
    today: () -> String,
    private val services: (conversation: () -> Conversation, history: () -> HistoryRepository) -> DesktopHarnessServices,
    private val cardsThroughWorkspace: Boolean = false,
    private val extensions: () -> List<ChatTool> = { emptyList() },
    private val recordQuestion: ((turn: String, prompt: String, question: String) -> Unit)? = null,
    private val target: (DispatchOrigin?, DesktopTaskHarness) -> String = { _, _ -> ConversationDeliveryProtocol.DESKTOP },
    consultation: ((AppSettings, String, String) -> JSONObject)? = null,
    onWorkspaceQuestion: (AppSettings, String, String, String, String, String) -> Unit =
        { _, _, _, _, _, _ -> },
    place: String = "电脑",
    journal: PersonalLog? = null,
    summarizeDelivery: ((String, String, DiagnosticSpan?) -> String)? = null,
    taskAnswerAuthorization: (String) -> (() -> Boolean) = { { true } },
    diagnosticUiSubscribed: () -> Boolean = { true },
    diagnosticNotificationSource: () -> String? = { null },
) {
    private val personalWorkspace = DesktopPersonalWorkspace(data)

    @Volatile private var selected: DesktopHarnessPlugin? = null
    @Volatile private var current: DesktopTaskHarness? = null

    /** The harness most recently opened; [open] must have run. */
    val harness: DesktopTaskHarness
        get() = requireNotNull(current) { "任务 Harness 尚未装配" }

    /** The plugin that made [harness]; read only to know whether it owns the conversation. */
    val plugin: DesktopHarnessPlugin?
        get() = selected

    /** The assistant's grant snapshot, resolved from the live harness scopes. */
    fun assistantAccess(): AssistantWorkspaceAccess = accessFor(settings.load())

    private fun accessFor(snapshot: AppSettings): AssistantWorkspaceAccess =
        AssistantWorkspaceAccess.resolve(personalWorkspace.effectiveSettings(snapshot)) { harness.scope(it) }

    /** Builds the selected plugin and the task harness from the harness services. */
    fun open(): DesktopTaskHarness {
        val values = services({ conversation }, { history })
        val context = PluginContext(CancelSignal(), mapOf(DesktopHarnessServices::class.java to values))
        val plugin = pluginHost.create(PluginKind.HARNESS, harnessId, context) as DesktopHarnessPlugin
        val opened = plugin.create(context)
        selected = plugin
        current = opened
        return opened
    }

    private fun capabilities(): (AppSettings, String, String, DispatchOrigin, CancelSignal) -> AssistantTurnCapabilities =
        { snapshot, turn, _, origin, signal ->
            signal.ensureActive()
            val harness = harness
            val binding = harness.bindAssistant(origin, turn, accessFor(snapshot), target(origin, harness))
            val extra = extensions()
            if (selected?.ownsConversation == true) {
                AssistantTurnCapabilities(extensions = extra, cardsThroughWorkspace = cardsThroughWorkspace)
            } else {
                AssistantTurnCapabilities(
                    extensions = extra,
                    recordQuestion = recordQuestion?.let { record ->
                        { prompt, request -> record(turn, prompt, request) }
                    },
                    workspaceTools = binding.tools,
                    completeWorkspaceReply = binding.completeReply,
                    cardsThroughWorkspace = cardsThroughWorkspace,
                )
            }
        }

    val chat: ChatController = ChatController(
        settingsRepository = settings,
        chatEngine = HarnessChatEngine({ current }, ChatSession(gateway)),
        capabilities = capabilities(),
        consultation = consultation,
        onWorkspaceQuestion = onWorkspaceQuestion,
        nativeWorkspaces = true,
        speech = speech,
        say = say,
        emitter = emitter,
        scope = scope,
    )

    private val conversationValue = Conversation(
        settingsRepository = settings,
        history = history,
        cards = cards,
        prompts = prompts,
        chat = chat,
        emitter = emitter,
        today = today,
        place = place,
        journal = journal,
        summarizeDelivery = summarizeDelivery,
        taskAnswerAuthorization = taskAnswerAuthorization,
        diagnosticUiSubscribed = diagnosticUiSubscribed,
        diagnosticNotificationSource = diagnosticNotificationSource,
    )

    /** The conversation in front of [chat]; opened by [open] through [services]. */
    val conversation: Conversation
        get() = conversationValue
}
