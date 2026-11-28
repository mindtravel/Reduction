package com.mindtravel.reduction.feature.chat.model

import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.core.settings.PromptSources
import com.mindtravel.reduction.harness.prompts.PromptPack
import com.mindtravel.reduction.feature.chat.data.CardRepository
import com.mindtravel.reduction.feature.chat.data.WorkflowPromptCards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SystemPromptTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun actualConversationReadsTheAssistantCardAndStoredModelChoice() {
        val stored = AppSettings().toJson().apply { getJSONObject("roleModels").getJSONObject("assistant").put("plugin", "dot-astra") }
        val settings = AppSettings.fromJson(stored.toString())
        assertEquals("dot-astra",settings.assistantProfile)
        val root = temp.newFolder()
        val cards = com.mindtravel.reduction.feature.chat.data.testCards(root)
        val name = "提示词/工作流/assistant"
        try {
            WorkflowPromptCards.bind(cards)
            fun prompt() = SystemPrompt.build(settings, "2026-11-24", "桌面", canDelegate = true)
            val default = prompt()
            assertTrue(cards.save(name, "由用户填写的助手职责 {{place}}"))
            assertTrue(prompt().startsWith("由用户填写的助手职责 桌面"))
            assertTrue(cards.save(name, "最新编辑 {{place}}"))
            assertTrue(prompt().startsWith("最新编辑 桌面"))
            assertTrue(cards.delete(name))
            assertEquals(default, prompt())
            WorkflowPromptCards.bind(com.mindtravel.reduction.feature.chat.data.testCards(root))
            assertEquals(default, prompt())
        } finally { PromptSources.clear() }
    }

    @Test fun oldPromptCardsRemainUntouchedAndOnlyTheCurrentNameControlsTheAssistant() {
        val root = temp.newFolder()
        val oldName = "提示词/工作流/super"
        val currentName = "提示词/工作流/assistant"
        val oldDocument = "<!doctype html><html><body><pre data-workflow-prompt='1'>旧版用户编辑 {{place}}</pre></body></html>"
        val cards = com.mindtravel.reduction.feature.chat.data.testCards(root)
        assertTrue(cards.save(oldName,oldDocument,"原始用途"))
        try {
            fun prompt() = SystemPrompt.build(AppSettings(), "2026-11-24", "手机")
            val default = prompt()
            val before = cards.store.snapshot()
            WorkflowPromptCards.bind(cards)
            assertEquals(default,prompt())
            assertEquals(before,cards.store.snapshot())
            assertEquals(oldDocument,cards.read(oldName))
            assertEquals("原始用途",cards.purpose(oldName))
            assertNull(cards.read(currentName))
            assertTrue(cards.save(currentName,"当前正式卡 {{place}}"))
            assertTrue(prompt().startsWith("当前正式卡 手机"))
            assertEquals(oldDocument,cards.read(oldName))
            assertTrue(cards.delete(currentName))
            val reopened = com.mindtravel.reduction.feature.chat.data.testCards(root)
            WorkflowPromptCards.bind(reopened)
            assertEquals(default,prompt())
            assertEquals(oldDocument,reopened.read(oldName))
            assertNull(reopened.read(currentName))
        } finally { PromptSources.clear() }
    }

    @Test fun upgradeKeepsBothEditsAndUsesOnlyTheCurrentCard() {
        val root = temp.newFolder()
        val cards = com.mindtravel.reduction.feature.chat.data.testCards(root)
        val oldName = "提示词/工作流/secretary"
        val currentName = "提示词/工作流/assistant"
        assertTrue(cards.save(oldName, "旧版用户编辑 {{place}}"))
        assertTrue(cards.save(currentName, "新版用户编辑 {{place}}"))
        try {
            fun prompt() = SystemPrompt.build(AppSettings(), "2026-11-24", "桌面", canDelegate = true)
            val default = prompt()
            WorkflowPromptCards.bind(cards)
            assertTrue(prompt().startsWith("新版用户编辑 桌面"))
            assertFalse(prompt().contains("旧版用户编辑"))
            assertEquals("旧版用户编辑 {{place}}", cards.read(oldName))
            assertEquals("新版用户编辑 {{place}}", cards.read(currentName))
            assertTrue(cards.delete(currentName))
            WorkflowPromptCards.bind(com.mindtravel.reduction.feature.chat.data.testCards(root))
            assertEquals(default, prompt())
        } finally { PromptSources.clear() }
    }
    @Test fun assistantPromptSelectionSurvivesChangingTheModel() {
        val snapshot = AppSettings().toJson().apply {
            getJSONObject("roleModels").getJSONObject("assistant").put("plugin", "dot-astra")
            put("promptLibrary", org.json.JSONObject("""{"versions":[{"id":"v1","model":"deepseek-flash","text":"默认测试提示"},{"id":"v2","model":"gpt-6.2-astra-dot","text":"专用测试提示"}],"assistantId":"v2"}"""))
        }
        val saved = AppSettings.fromJson(snapshot.toString())
        assertEquals("v2", saved.promptLibrary.assistantId)
        assertEquals(listOf("默认测试提示", "专用测试提示"), saved.promptLibrary.versions.map { it.text })
        val dot = SystemPrompt.build(saved, "2026-01-02", "电脑")
        assertTrue(dot.contains("专用测试提示"))
        assertFalse(dot.contains("默认测试提示"))
        val otherAssistant = saved.roleModels.assistant.copy(plugin = "deepseek")
        val other = SystemPrompt.build(saved.copy(roleModels = saved.roleModels.copy(assistant = otherAssistant)), "2026-01-02", "电脑")
        assertFalse(other.contains("默认测试提示"))
        assertTrue(other.contains("专用测试提示"))
    }
    @Test fun resourceCompositionPreservesBaseOptionalSupplementAndDialogueOrder() {
        PromptSources.clear()
        val text = "补充第一段\n---\n补充第二段\n"
        val version = com.mindtravel.reduction.core.settings.PromptVersion("literal","unchanged-label",text)
        val settings = AppSettings(promptLibrary=com.mindtravel.reduction.core.settings.PromptLibrary(listOf(version),version.id))
        val date = "2026-01-02"
        val base = PromptPack.resource("workflow/assistant").body.replace("{{name}}",settings.assistantName.ifBlank { "Reduction" })
            .replace("{{place}}","电脑").replace("{{date}}",date)
        val dialogue = PromptPack.resource("workflow/assistant-dialogue").body
        assertEquals(base + "\n" + text + "\n" + dialogue,SystemPrompt.build(settings,date,"电脑",true))
        val disabled = settings.copy(promptLibrary=settings.promptLibrary.copy(assistantId=""))
        assertEquals(base + "\n" + dialogue,SystemPrompt.build(disabled,date,"电脑",true))
        assertEquals("unchanged-label",settings.promptLibrary.forAssistant()?.model)
    }

    @Test fun enabledAssistantUsesTheShortDialogueInstructions() {
        val prompt = SystemPrompt.build(AppSettings(),"2026-01-02","电脑",canDelegate=true)
        assertTrue(prompt.contains("总结结果"))
        assertFalse(prompt.contains("delegate_task"))
        listOf("run_agent","read_card","zhihu_cli","web_search","calculator").forEach { assertFalse(prompt.contains(it)) }
    }

    @Test fun unavailableDelegationLeavesChatToolFree() {
        val settings = AppSettings(opencodeEnabled = true, opencodeWriteEnabled = true,
            webSearchEnabled = true, calculatorEnabled = true)
        val system = SystemPrompt.build(settings, "2026-01-02", "电脑")
        assertTrue(system.contains("纯聊天"))
        for (tool in listOf("run_agent", "web_search", "calculator", "read_card")) {
            assertFalse(system.contains(tool))
        }
    }
}
