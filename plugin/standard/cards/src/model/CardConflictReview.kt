package com.mindtravel.reduction.plugin.standard.cards.model

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.lifecycle.loop.ModelResponseCollector
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog

/** Read-only review of conflicting public text. The caller alone can persist a decision. */
fun reviewCardConflict(sessions: CardModelSessionFactory, settings: AppSettings, differences: String, prompts: PromptCatalog): String {
    val prompt = prompts.resource("workflow/card-conflict").body
    val summary = sessions.open(settings).use { session ->
        ModelResponseCollector.collect(session, ModelInput(listOf(ChatMessage(Role.SYSTEM, prompt),
            ChatMessage(Role.USER, differences)), emptyList(), 0.0)).content
    }
    return summary.trim().ifEmpty { "请核对下面两种修改。" }
}
