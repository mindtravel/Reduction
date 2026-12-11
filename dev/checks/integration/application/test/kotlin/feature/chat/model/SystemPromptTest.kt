package com.mindtravel.reduction.checks.application.feature.chat.model

import com.mindtravel.reduction.checks.application.core.card.editorDelete
import com.mindtravel.reduction.checks.application.core.card.editorMove
import com.mindtravel.reduction.checks.application.core.card.editorRestore

import com.mindtravel.reduction.plugin.standard.chat.prompt.SystemPrompt

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.skill.PromptSources
import com.mindtravel.reduction.plugin.skill.PromptPack
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.WorkflowPromptCards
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
        val stored = AppSettings().toJson().apply { getJSONObject("roleModels").getJSONObject("assistant").put("plugin", "deepseek") }
        val settings = AppSettings.fromJson(stored.toString())
        assertEquals("deepseek",settings.assistantProfile)
        val root = temp.newFolder()
        val cards = com.mindtravel.reduction.checks.application.feature.chat.data.testCards(root)
        val name = "提示词/工作流/assistant"
        try {
            WorkflowPromptCards.bind(cards, PromptSources)
            fun prompt() = SystemPrompt.build(PromptPack, settings, "2026-11-24", "桌面", canDelegate = true)
            val default = prompt()
            assertTrue(cards.save(name, "由用户填写的助手职责 {{place}}"))
            assertTrue(prompt().startsWith("由用户填写的助手职责 桌面"))
            assertTrue(cards.save(name, "最新编辑 {{place}}"))
            assertTrue(prompt().startsWith("最新编辑 桌面"))
            assertTrue(cards.editorDelete(name))
            assertEquals(default, prompt())
            WorkflowPromptCards.bind(com.mindtravel.reduction.checks.application.feature.chat.data.testCards(root), PromptSources)
            assertEquals(default, prompt())
        } finally { PromptSources.clear() }
    }

    @Test fun oldPromptCardsRemainUntouchedAndOnlyTheCurrentNameControlsTheAssistant() {
        val root = temp.newFolder()
        val oldName = "提示词/工作流/super"
        val currentName = "提示词/工作流/assistant"
        val oldDocument = "<!doctype html><html><body><pre data-workflow-prompt='1'>旧版用户编辑 {{place}}</pre></body></html>"
        val cards = com.mindtravel.reduction.checks.application.feature.chat.data.testCards(root)
        assertTrue(cards.save(oldName,oldDocument,"原始用途"))
        try {
            fun prompt() = SystemPrompt.build(PromptPack, AppSettings(), "2026-11-24", "手机")
            val default = prompt()
            val before = cards.store.snapshot()
            WorkflowPromptCards.bind(cards, PromptSources)
            assertEquals(default,prompt())
            assertEquals(before,cards.store.snapshot())
            assertEquals(oldDocument,cards.read(oldName))
            assertEquals("原始用途",cards.purpose(oldName))
            assertNull(cards.read(currentName))
            assertTrue(cards.save(currentName,"当前正式卡 {{place}}"))
            assertTrue(prompt().startsWith("当前正式卡 手机"))
            assertEquals(oldDocument,cards.read(oldName))
            assertTrue(cards.editorDelete(currentName))
            val reopened = com.mindtravel.reduction.checks.application.feature.chat.data.testCards(root)
            WorkflowPromptCards.bind(reopened, PromptSources)
            assertEquals(default,prompt())
            assertEquals(oldDocument,reopened.read(oldName))
            assertNull(reopened.read(currentName))
        } finally { PromptSources.clear() }
    }

    @Test fun upgradeKeepsBothEditsAndUsesOnlyTheCurrentCard() {
        val root = temp.newFolder()
        val cards = com.mindtravel.reduction.checks.application.feature.chat.data.testCards(root)
        val oldName = "提示词/工作流/secretary"
        val currentName = "提示词/工作流/assistant"
        assertTrue(cards.save(oldName, "旧版用户编辑 {{place}}"))
        assertTrue(cards.save(currentName, "新版用户编辑 {{place}}"))
        try {
            fun prompt() = SystemPrompt.build(PromptPack, AppSettings(), "2026-11-24", "桌面", canDelegate = true)
            val default = prompt()
            WorkflowPromptCards.bind(cards, PromptSources)
            assertTrue(prompt().startsWith("新版用户编辑 桌面"))
            assertFalse(prompt().contains("旧版用户编辑"))
            assertEquals("旧版用户编辑 {{place}}", cards.read(oldName))
            assertEquals("新版用户编辑 {{place}}", cards.read(currentName))
            assertTrue(cards.editorDelete(currentName))
            WorkflowPromptCards.bind(com.mindtravel.reduction.checks.application.feature.chat.data.testCards(root), PromptSources)
            assertEquals(default, prompt())
        } finally { PromptSources.clear() }
    }
    @Test fun assistantPromptSelectionSurvivesChangingTheModel() {
        val snapshot = AppSettings().toJson().apply {
            getJSONObject("roleModels").getJSONObject("assistant").put("plugin", "deepseek")
            put("promptLibrary", org.json.JSONObject("""{"versions":[{"id":"v1","model":"deepseek-flash","text":"默认测试提示"},{"id":"v2","model":"deepseek-flash","text":"专用测试提示"}],"assistantId":"v2"}"""))
        }
        val saved = AppSettings.fromJson(snapshot.toString())
        assertEquals("v2", saved.promptLibrary.assistantId)
        assertEquals(listOf("默认测试提示", "专用测试提示"), saved.promptLibrary.versions.map { it.text })
        val dot = SystemPrompt.build(PromptPack, saved, "2026-01-02", "电脑")
        assertTrue(dot.contains("专用测试提示"))
        assertFalse(dot.contains("默认测试提示"))
        val otherAssistant = saved.roleModels.assistant.copy(plugin = "deepseek")
        val other = SystemPrompt.build(PromptPack, saved.copy(roleModels = saved.roleModels.copy(assistant = otherAssistant)), "2026-01-02", "电脑")
        assertFalse(other.contains("默认测试提示"))
        assertTrue(other.contains("专用测试提示"))
    }
    @Test fun resourceCompositionPreservesBaseOptionalSupplementAndDialogueOrder() {
        PromptSources.clear()
        val text = "补充第一段\n---\n补充第二段\n"
        val version = com.mindtravel.reduction.runtime.api.prompt.PromptVersion("literal","unchanged-label",text)
        val settings = AppSettings(promptLibrary=com.mindtravel.reduction.runtime.api.prompt.PromptLibrary(listOf(version),version.id))
        val date = "2026-01-02"
        val base = PromptPack.resource("workflow/assistant").body.replace("{{name}}",settings.assistantName.ifBlank { "Reduction" })
            .replace("{{place}}","电脑").replace("{{date}}",date)
        val disabled = settings.copy(promptLibrary=settings.promptLibrary.copy(assistantId=""))
        for (canDelegate in listOf(false, true)) {
            val tailId = if (canDelegate) "workflow/assistant-dialogue" else "workflow/chat"
            val dialogue = PromptPack.resource(tailId).body
            val assembly = SystemPrompt.assemble(PromptPack, settings,date,"电脑",canDelegate)
            assertEquals(listOf("workflow/assistant", "assistant/supplement/literal", tailId), assembly.sources.map { it.id })
            assertEquals(base + "\n" + text + "\n" + dialogue,assembly.text)
            assertEquals(base + "\n" + dialogue,SystemPrompt.build(PromptPack, disabled,date,"电脑",canDelegate))
        }
        assertEquals("unchanged-label",settings.promptLibrary.forAssistant()?.model)
    }

    // Decided 2026-12-10 after session f06c8f86: the prompt says which tool answers the user,
    // because a model that cannot be forced to call a tool otherwise writes plain text. How to
    // fill the fields stays in the tool's own description, which the user owns and revises.
    @Test fun packagedAssistantNamesTheReplyToolAndLeavesItsFieldsToTheTool() {
        PromptSources.clear()
        val body = PromptPack.resource("workflow/assistant").body
        val tool = com.mindtravel.reduction.plugin.standard.chat.reply.SubmitReplyTool().spec
        assertEquals("submit_reply", tool.name)
        assertTrue("The prompt names the tool that answers the user", body.contains(tool.name))
        for (field in listOf("summary", "spoken", "full_reply")) assertFalse(body.contains(field))
        assertFalse("The old marker protocol is not a prompt contract", body.contains("【口播】"))
        assertEquals(listOf("summary", "spoken", "full_reply"), tool.parameters.map { it.name })
        assertFalse("Only the full reply is optional",
            tool.parameters.first { it.name == "full_reply" }.required)
        assertTrue(tool.parameters.filterNot { it.name == "full_reply" }.all { it.required })
        for (canDelegate in listOf(false, true)) {
            val prompt = SystemPrompt.build(PromptPack, AppSettings(), "2026-11-30", "电脑", canDelegate)
            assertTrue(prompt.contains(tool.name))
            assertFalse(prompt.contains("【口播】"))
        }
    }

    @Test fun configuredInstalledDefaultUsesNewContractWithoutRewritingItsOriginalFile() {
        PromptSources.clear()
        val root = temp.newFolder()
        // Verbatim assistant default from the installed pre-speech candidate, with Windows line endings.
        val old = "你是 {{name}}，运行在{{place}}上的对话助手。今天是 {{date}}。\r\n"
        val original = java.io.File(root, "workflow/prompts/assistant.txt")
        original.parentFile.mkdirs()
        original.writeBytes(old.toByteArray(Charsets.UTF_8))
        val before = original.readBytes()
        val packaged = PromptPack.resource("workflow/assistant")
        assertTrue("Fixture must be the known retired default", PromptSources.isRetiredDefault(packaged, old))
        try {
            repeat(2) {
                PromptSources.configure(root)
                assertEquals(packaged.source, PromptPack.resource("workflow/assistant").source)
                assertTrue(SystemPrompt.build(PromptPack, AppSettings(), "2026-11-30", "电脑").contains("运行在电脑上的对话助手"))
                org.junit.Assert.assertArrayEquals("Resolving an old default must preserve its original bytes", before, original.readBytes())
                PromptSources.clear()
            }
        } finally { PromptSources.clear() }
    }

    @Test fun configuredCustomAssistantKeepsItsBytesAndRemainsTheSelectedSource() {
        PromptSources.clear()
        val root = temp.newFolder()
        val custom = "  用户定稿的助手职责 {{place}}\r\n\r\n    保留原缩进和独立表达。\r\n"
        val original = java.io.File(root, "workflow/prompts/assistant.txt")
        original.parentFile.mkdirs()
        original.writeBytes(custom.toByteArray(Charsets.UTF_8))
        val before = original.readBytes()
        assertFalse(PromptSources.isRetiredDefault(PromptPack.resource("workflow/assistant"), custom))
        try {
            repeat(2) {
                PromptSources.configure(root)
                assertEquals(custom, PromptPack.resource("workflow/assistant").source)
                assertTrue(SystemPrompt.build(PromptPack, AppSettings(), "2026-11-30", "电脑").startsWith(custom.trim().replace("{{place}}", "电脑")))
                org.junit.Assert.assertArrayEquals(before, original.readBytes())
                PromptSources.clear()
            }
        } finally { PromptSources.clear() }
    }

    @Test fun enabledAssistantUsesTheShortDialogueInstructions() {
        val prompt = SystemPrompt.build(PromptPack, AppSettings(),"2026-01-02","电脑",canDelegate=true)
        // The dialogue instructions state goals; which tool does what is in the tool declarations.
        assertTrue(prompt.contains("把用户的完整需求整理好交给对应的工作区"))
        assertFalse("The list of things that must be handed over is gone", prompt.contains("必须派工"))
        assertFalse(prompt.contains("Chief"))
        assertFalse(prompt.contains("delegate_task"))
        listOf("run_agent","read_card","zhihu_cli","web_search","calculator").forEach { assertFalse(prompt.contains(it)) }
    }

    @Test fun unavailableDelegationLeavesChatToolFree() {
        val settings = AppSettings(webSearchEnabled = true, calculatorEnabled = true)
        val system = SystemPrompt.build(PromptPack, settings, "2026-01-02", "电脑")
        assertTrue(system.contains("纯聊天"))
        for (tool in listOf("run_agent", "web_search", "calculator", "read_card")) {
            assertFalse(system.contains(tool))
        }
    }
}
