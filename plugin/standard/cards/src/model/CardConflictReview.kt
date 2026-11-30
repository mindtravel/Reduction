package com.mindtravel.reduction.feature.cards.model

import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.harness.loop.ModelResponseCollector
import com.mindtravel.reduction.model.chat.ChatMessage
import com.mindtravel.reduction.model.chat.ModelInput
import com.mindtravel.reduction.model.chat.Role

/** Read-only review of conflicting public text. The caller alone can persist a decision. */
fun reviewCardConflict(sessions: CardModelSessionFactory, settings: AppSettings, differences: String): String {
    val prompt = com.mindtravel.reduction.harness.prompts.PromptPack.resource("workflow/card-conflict").body
    val summary = sessions.open(settings).use { session ->
        ModelResponseCollector.collect(session, ModelInput(listOf(ChatMessage(Role.SYSTEM, prompt),
            ChatMessage(Role.USER, differences)), emptyList(), 0.0)).content
    }
    return summary.trim().ifEmpty { "请核对下面两种修改。" }
}
