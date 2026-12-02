package com.mindtravel.reduction.standard.chat.model

import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.harness.prompts.PromptPack
import com.mindtravel.reduction.harness.prompts.PromptResource

object SystemPrompt {
    data class Assembly(val text: String, val sources: List<PromptResource>)
    fun build(settings: AppSettings, date: String, place: String, canDelegate: Boolean = false): String =
        assemble(settings, date, place, canDelegate).text

    fun assemble(settings: AppSettings, date: String, place: String, canDelegate: Boolean = false): Assembly {
        val supplement = settings.promptLibrary.forAssistant()?.takeIf { it.text.isNotBlank() }?.let {
            PromptResource.text("assistant/supplement/${it.id}",it.text)
        }
        val sources = PromptPack.assistant(supplement,canDelegate)
        val text = PromptPack.render(sources,separator="\n") { resource ->
            if (resource.id == "workflow/assistant") resource.body
                .replace("{{name}}",settings.assistantName.ifBlank { "Reduction" })
                .replace("{{place}}",place).replace("{{date}}",date)
            else resource.body
        }
        return Assembly(text, sources)
    }
}
