package com.mindtravel.reduction.checks.application.feature.chat.data

import com.mindtravel.reduction.plugin.standard.cards.WorkflowPromptCards
import com.mindtravel.reduction.plugin.standard.cards.path

import com.mindtravel.reduction.plugin.skill.PromptSources
import com.mindtravel.reduction.plugin.skill.PromptPack
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RetiredWorkflowPromptsTest {
    @get:Rule val temp = TemporaryFolder()
    @After fun clearSources() = PromptSources.clear()

    @Test fun installedDefaultsYieldToPackagedTextAndUserEditsSurvive() {
        val config = temp.newFolder()
        val prompts = File(config, "workflow/prompts").apply { check(mkdirs()) }
        val cards = testCards(temp.newFolder())

        for ((name, old) in previousDefaults) {
            File(prompts, "$name.txt").writeText("  " + old.replace("\n", "\r\n") + "\r\n")
        }
        PromptSources.configure(config)

        for ((name, old) in previousDefaults) {
            val id = "workflow/$name"
            val expected = PromptPack.definitions.single { it.id == id }.body
            assertNotEquals(id, old, expected)
            assertEquals("installed config for $id", expected, PromptPack.resource(id).body)
            val path = "提示词/工作流/$name"
            val document = "<!doctype html><html><body><pre>$old</pre></body></html>"
            val oldCard = cards.create(path, document)
            WorkflowPromptCards.bind(cards, PromptSources)
            assertEquals("synced card for $id", expected, PromptPack.resource(id).body)
            val editedCard = cards.create(path, expected)
            assertEquals("both defaults for $id", expected, PromptPack.resource(id).body)
            val edited = old + "（保留我的编辑）"
            assertTrue(cards.save(editedCard.value, edited))
            assertEquals("user edit for $id", edited, PromptPack.resource(id).body)
            val other = cards.create(path, "另一份正式版本")
            val error = assertThrows(IllegalArgumentException::class.java) { PromptPack.resource(id) }
            assertTrue(error.message.orEmpty().contains(editedCard.value))
            assertTrue(error.message.orEmpty().contains(other.value))
            assertFalse(error.message.orEmpty().contains(oldCard.value))
            assertEquals(document, cards.read(oldCard.value))
            assertEquals("  " + old.replace("\n", "\r\n") + "\r\n", File(prompts, "$name.txt").readText())
        }
    }

    @Test fun skippedCardFallsThroughToCustomConfigAndHashesAreScopedToTheirRole() {
        val config = temp.newFolder()
        val prompts = File(config, "workflow/prompts").apply { check(mkdirs()) }
        val oldChat = previousDefaults.getValue("chat")
        File(prompts, "chat.txt").writeText("我的聊天配置")
        File(prompts, "consult.txt").writeText(oldChat)
        val cards = testCards(temp.newFolder())
        cards.create("提示词/工作流/chat", oldChat)
        PromptSources.configure(config)
        WorkflowPromptCards.bind(cards, PromptSources)
        assertEquals("我的聊天配置", PromptPack.resource("workflow/chat").body)
        assertEquals(oldChat, PromptPack.resource("workflow/consult").body)
        cards.create("提示词/工作流/consult", previousDefaults.getValue("assistant-dialogue"))
        assertEquals(previousDefaults.getValue("assistant-dialogue"), PromptPack.resource("workflow/consult").body)
    }
}

// Copies that the previous package could leave in installed configs or synced cards.
private val previousDefaults = mapOf(
    "chat" to "当前为纯聊天模式。根据对话与用户附上的材料直接回答。",
    "assistant-dialogue" to "把需求和限制转给对应的 Chief。收到回复后，必要时读卡核对，再向用户总结结果、给出交付链接。有待决定的事，直接问用户。",
    "consult" to "根据本工作区记录回答用户，说明依据和缺口。需要执行时，引导用户交给 Assistant。",
)
