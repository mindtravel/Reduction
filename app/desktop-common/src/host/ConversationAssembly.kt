package com.mindtravel.reduction.app.desktopcommon.host

import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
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
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.mindtravel.reduction.logging.diagnostics.Logs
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
    harnessId: String,
    data: File,
    private val settings: SettingsGateway,
    private val history: HistoryRepository,
    cards: CardRepository,
    prompts: PromptCatalog,
    private val gateway: ChatGateway,
    emitter: EventSink,
    speech: SpeechController,
    say: (Cue) -> Unit,
    private val scope: CoroutineScope,
    today: () -> String,
    private val services: (conversation: () -> Conversation, history: () -> HistoryRepository) -> DesktopHarnessServices,
    private val cardsThroughWorkspace: Boolean = false,
    private val extensions: () -> List<ChatTool> = { emptyList() },
    consultation: ((AppSettings, String, String) -> JSONObject)? = null,
    place: String = "电脑",
    journal: PersonalLog? = null,
    summarizeDelivery: ((String, String, DiagnosticSpan?) -> String)? = null,
    diagnosticUiSubscribed: () -> Boolean = { true },
    diagnosticNotificationSource: () -> String? = { null },
) {
    /** A stored setting may still name the removed old harness; it now means the one beta harness. */
    private val harnessId = if (harnessId == "superagent") "superagent-beta" else harnessId
    private val workspace = DesktopBetaWorkspace(data)

    @Volatile private var current: TaskHarness? = null

    /** The harness most recently opened; [open] must have run. */
    val harness: TaskHarness
        get() = requireNotNull(current) { "任务 Harness 尚未装配" }

    /** The assistant's grant snapshot, resolved from the live harness scopes. */
    fun assistantAccess(): AssistantWorkspaceAccess = accessFor(settings.load())

    private fun accessFor(snapshot: AppSettings): AssistantWorkspaceAccess =
        AssistantWorkspaceAccess.resolve(workspace.effectiveSettings(snapshot)) { harness.scope(it) }

    /** Builds the selected plugin and the task harness from the harness services. */
    fun open(): TaskHarness {
        val values = services({ conversation }, { history })
        val context = PluginContext(CancelSignal(), mapOf(DesktopHarnessServices::class.java to values))
        val plugin = pluginHost.create(PluginKind.HARNESS, harnessId, context) as DesktopHarnessPlugin
        val opened = plugin.create(context)
        current = opened
        // Messages the last process saved but never answered; the engine waits for its runtime, so off this thread.
        scope.launch(Dispatchers.IO) {
            runCatching { conversation.recoverUnanswered() }
                .onFailure { Logs.add("Unanswered message recovery failed: " + it.javaClass.simpleName) }
        }
        return opened
    }

    private fun capabilities(): (AppSettings, String, String, DispatchOrigin, CancelSignal) -> AssistantTurnCapabilities =
        { snapshot, _, _, _, signal ->
            signal.ensureActive()
            AssistantTurnCapabilities(extensions = extensions(), cardsThroughWorkspace = cardsThroughWorkspace)
        }

    /** Routes each turn to the engine of the harness open at that moment; falls back to the host session. */
    private val fallbackChat = ChatSession(gateway)
    val chat: ChatController = ChatController(
        settingsRepository = settings,
        chatEngine = object : ChatEngine {
            override fun queued(previous: DispatchOrigin, origin: DispatchOrigin, text: String,
                                images: List<ChatImage>, onNotJoined: (String?) -> Unit, onJoined: () -> Unit): Boolean =
                current?.conversation()?.queued(previous, origin, text, images, onNotJoined, onJoined) == true
            override fun holds(origin: DispatchOrigin): Boolean? = current?.conversation()?.holds(origin)
            override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) =
                (current?.conversation() ?: fallbackChat).run(request, tools, callbacks)
        },
        capabilities = capabilities(),
        consultation = consultation,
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
        diagnosticUiSubscribed = diagnosticUiSubscribed,
        diagnosticNotificationSource = diagnosticNotificationSource,
    )

    /** The conversation in front of [chat]; opened by [open] through [services]. */
    val conversation: Conversation
        get() = conversationValue
}
