package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.settings.ModelEndpoint
import com.mindtravel.reduction.runtime.config.AppSettings

/** Compatibility owner for one bound model session. Provider state lives in the model module. */
sealed interface ToolLifetime {
    data object Response : ToolLifetime

    class Run : ToolLifetime, AutoCloseable {
        private var active: ModelSession? = null
        private var pending: ModelContinuation? = null
        private var closed = false
        @Synchronized fun session(gateway: ChatGateway, request: ChatRequest): ModelSession {
            if (closed) throw ModelFailure(ModelFailureKind.CLOSED, "模型会话已关闭")
            val expected = modelBinding(request)
            active?.let {
                if (it.binding != expected) throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "运行中的模型绑定已变化")
                return it
            }
            val created = gateway.openModelSession(request.copy(toolLifetime = this))
            if (created.binding != expected) {
                created.close()
                throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "模型工厂返回了错误绑定")
            }
            try { pending?.let(created::importContinuation) }
            catch (failure: Throwable) { try { created.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }; throw failure }
            active = created
            pending = null
            return created
        }
        @Synchronized fun importContinuation(value: ModelContinuation) {
            if (closed) throw ModelFailure(ModelFailureKind.CLOSED, "模型会话已关闭")
            val owner = active
            if (owner != null) owner.importContinuation(value) else pending = value
        }
        @Synchronized fun exportContinuation(): ModelContinuation? {
            if (closed) throw ModelFailure(ModelFailureKind.CLOSED, "模型会话已关闭")
            return active?.exportContinuation() ?: pending
        }
        override fun close() {
            val owner = synchronized(this) {
                if (closed) return
                closed = true
                pending = null
                active.also { active = null }
            }
            owner?.close()
        }
    }
}

data class ChatRequest(
    val apiKey: String,
    val model: String,
    val messages: List<ChatMessage>,
    val tools: List<ToolSpec>,
    val temperature: Double = 0.7,
    val turnId: String = "",
    val relatedRuns: List<Int> = emptyList(),
    val modelPlugin: String = "",
    val apiBase: String = "",
    val cancellation: com.mindtravel.reduction.runtime.api.CancelSignal = com.mindtravel.reduction.runtime.api.CancelSignal(),
    val requireTool: Boolean = false,
    val toolLifetime: ToolLifetime = ToolLifetime.Response,
    val pluginOptions: ModelPluginOptions = ModelPluginOptions(),
    /** The saved entry's protocol and request headers; only a custom entry leaves the defaults. */
    val endpoint: ModelEndpoint = ModelEndpoint(),
    val diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null,
    val diagnosticSources: org.json.JSONArray = org.json.JSONArray(),
    val diagnosticRequestId: String? = null,
    /** The saved user message this turn answers; a harness that owns the conversation dispatches from it. */
    val origin: com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin? = null
)

const val DICTATION_PROMPT_ID = "workflow/dictation"

/** Turn a spoken transcript into written text. Shared by the desktop input method and the phone pet. */
fun tidyDictation(gateway: ChatGateway, settings: AppSettings, prompt: String, spoken: String,
                  diagnostic: DiagnosticSpan? = null): String {
    require(!settings.missingAssistantApi) { "请先配置助手的对话模型" }
    val written = StringBuilder()
    val api = settings.assistantApi
    val messages = listOf(ChatMessage(Role.SYSTEM, prompt), ChatMessage(Role.USER, spoken))
    gateway.stream(ChatRequest(
        apiKey = api?.key.orEmpty(),
        model = settings.assistantModel,
        messages = messages,
        tools = emptyList(),
        temperature = 0.2,
        modelPlugin = settings.assistantProfile,
        apiBase = api?.baseUrl.orEmpty(),
        pluginOptions = api?.pluginOptions ?: ModelPluginOptions(),
        endpoint = api?.endpoint ?: ModelEndpoint(),
        diagnostic = diagnostic,
        diagnosticSources = DiagnosticMaterials.snapshot(messages, "dictation_assembly",
            diagnostic?.traceId ?: "dictation")
    )) { event ->
        when (event) {
            is ChatStreamEvent.Content -> written.append(event.text)
            is ChatStreamEvent.Failure -> throw IllegalStateException(event.message)
            else -> Unit
        }
    }
    return written.toString().trim().replace(Regex("\\s*\\n+\\s*"), " ")
}

