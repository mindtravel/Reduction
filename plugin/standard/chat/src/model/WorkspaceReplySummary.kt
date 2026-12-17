package com.mindtravel.reduction.plugin.standard.chat.model

import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.Role
import org.json.JSONObject

/** Render a delivered reply in the Assistant's voice, without starting another task. */
fun summarizeWorkspaceReply(model: ChatGateway, settings: AppSettings, request: String, reply: String,
    diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null,
    cancellation: com.mindtravel.reduction.runtime.api.CancelSignal = com.mindtravel.reduction.runtime.api.CancelSignal()): String {
    val instructions = "针对用户原需求，简短总结 Chief 已交付的结果。保留结论和未完成事项，只写给用户看的正文。"
    val messages = listOf(ChatMessage(Role.SYSTEM, instructions),
        ChatMessage(Role.USER, JSONObject().put("用户需求", request).put("Chief回复", reply).toString()))
    val text = StringBuilder()
    model.stream(ChatRequest(settings.assistantApi?.key.orEmpty(), settings.assistantModel, messages,
        emptyList(), modelPlugin = settings.assistantProfile, apiBase = settings.assistantApi?.baseUrl.orEmpty(),
        pluginOptions = settings.assistantApi?.pluginOptions ?: ModelPluginOptions(),
        endpoint = settings.assistantApi?.endpoint ?: com.mindtravel.reduction.runtime.api.settings.ModelEndpoint(), diagnostic = diagnostic, cancellation = cancellation,
        diagnosticSources = DiagnosticMaterials.snapshot(messages, "orchestrator_delivery_summary_assembly",
            diagnostic?.businessRefs?.optString("deliveryId")?.takeIf(String::isNotBlank) ?: "assistant/orchestrator-summary"))) {
        when (it) {
            is ChatStreamEvent.Content -> text.append(it.text)
            is ChatStreamEvent.Failure -> error(it.message)
            else -> Unit
        }
    }
    return text.toString().trim().ifEmpty { reply }
}
