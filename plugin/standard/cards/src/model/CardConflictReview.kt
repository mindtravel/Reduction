package com.mindtravel.reduction.feature.chat.model

import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.model.chat.*

/** Read-only review of conflicting public text. The caller alone can persist a decision. */
fun reviewCardConflict(model: ChatGateway, settings: AppSettings, differences: String): String {
    val summary = StringBuilder()
    val prompt = com.mindtravel.reduction.harness.prompts.PromptPack.resource("workflow/card-conflict").body
    model.stream(ChatRequest(settings.assistantApi?.key.orEmpty(),settings.assistantModel,listOf(ChatMessage(Role.SYSTEM,prompt),
        ChatMessage(Role.USER,differences)),emptyList(),0.0, modelPlugin = settings.assistantProfile, apiBase = settings.assistantApi?.baseUrl.orEmpty(),
        pluginOptions = settings.assistantApi?.pluginOptions ?: ModelPluginOptions())) {
        when(it) {
            is ChatStreamEvent.Content -> summary.append(it.text)
            is ChatStreamEvent.Failure -> error(it.message)
            else -> Unit
        }
    }
    return summary.toString().trim().ifEmpty { "请核对下面两种修改。" }
}
