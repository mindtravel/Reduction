package com.mindtravel.reduction.plugin.standard.chat.prompt

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.prompt.PromptResource

object SystemPrompt {
    data class Assembly(val text: String, val sources: List<PromptResource>)
    fun build(prompts: PromptCatalog, settings: AppSettings, date: String, place: String, canDelegate: Boolean = false): String =
        assemble(prompts, settings, date, place, canDelegate).text

    fun assemble(prompts: PromptCatalog, settings: AppSettings, date: String, place: String, canDelegate: Boolean = false): Assembly {
        val supplement = settings.promptLibrary.forAssistant()?.takeIf { it.text.isNotBlank() }?.let {
            PromptResource.text("assistant/supplement/${it.id}",it.text)
        }
        val sources = prompts.assistant(supplement,canDelegate)
        val text = prompts.render(sources,separator="\n") { resource ->
            if (resource.id == "workflow/assistant") resource.body
                .replace("{{name}}",settings.assistantName.ifBlank { "Reduction" })
                .replace("{{place}}",place).replace("{{date}}",date)
            else resource.body
        }
        return Assembly(text, sources)
    }
}
