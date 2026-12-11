package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.api.card.CardWriteTarget
import com.mindtravel.reduction.runtime.api.materials.CardId
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.prompt.PromptResource
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** The user editor, the agent CardTool and CardCommit.save share one new-card rule. */
class CardCreateStrategyTest {
    private val path = "工作/新建"
    private val prompts = object : PromptCatalog {
        override fun resource(id: String) = PromptResource.text(id, "")
        override fun assistant(supplement: PromptResource?, canDelegate: Boolean) = emptyList<PromptResource>()
        override fun render(parts: List<PromptResource>, separator: String, body: (PromptResource) -> String) =
            parts.joinToString(separator, transform = body)
    }

    private fun fixture(): Pair<CardRepository, CardTool> {
        val directory = Files.createTempDirectory("card-create-strategy-").toFile()
        val cards = CardRepository(PersonalStore(JdbcLedger(File(directory, "personal.sqlite3"))), directory)
        cards.create(path, "existing")
        val files = object : CardFileAccess {
            override fun tool(settings: WorkspaceDirectoryGrants, commit: CardCommit?): ChatTool = object : ChatTool {
                override val spec = ToolSpec("unused", "", emptyList())
                override fun execute(argumentsJson: String) = ""
            }
            override fun preview(name: String, source: String, page: Int, author: Boolean) = error("unused")
            override fun exportedPage(file: File, page: Int) = error("unused")
            override fun exportToClipboard(settings: WorkspaceDirectoryGrants, card: String, format: String, commit: CardCommit?) = error("unused")
        }
        val tool = CardTool(cards, files, AppSettings(), prompts = prompts, libraryRoot = directory)
        return cards to tool
    }

    private fun editorCreate(cards: CardRepository): String {
        val request = JSONObject().put("scope", cards.cardWriteScope())
            .put("operationId", UUID.randomUUID().toString())
            .put("action", "create").put("path", path).put("content", "<p>new</p>")
        return JSONObject(cards.submitCardWrite(request.toString())).getString("status")
    }

    private fun agentCreate(tool: CardTool, name: String = path): String? = try {
        tool.execute(JSONObject().put("card", name)
            .put("do", JSONObject().put("create", "<p>new</p>")).toString(),
            CardCommit(null, CardId.new(), {}, {}), null)
        null
    } catch (problem: ToolProblem) {
        problem.code
    }

    private fun commitCreate(cards: CardRepository): String {
        val target = CardWriteTarget(cards.cardWriteScope(), null, path, null, null)
        return CardCommit(null, CardId.new(), {}, {}).save(cards, target, "<p>new</p>")
    }

    @Test fun allThreeCreateEntriesRejectAnExistingPathTheSameWay() {
        val (cards, tool) = fixture()
        assertEquals("path_conflict", editorCreate(cards))
        assertEquals("path_conflict", agentCreate(tool))
        assertEquals("path_conflict", commitCreate(cards))
        assertEquals("existing", cards.read(path))
        assertEquals(1, cards.findCards(path).size)
    }

    @Test fun allThreeCreateEntriesStillCreateANewPath() {
        val (cards, tool) = fixture()
        assertEquals(null, agentCreate(tool, "工作/另一个代理"))
        assertEquals("created", editorCreate(cards, "工作/另一个"))
        assertEquals("saved", commitCreate(cards, "工作/第三个"))
        for (name in listOf("工作/另一个代理", "工作/另一个", "工作/第三个"))
            assertTrue(name, cards.read(name).orEmpty().contains("<p>new</p>"))
    }

    private fun editorCreate(cards: CardRepository, name: String): String {
        val request = JSONObject().put("scope", cards.cardWriteScope())
            .put("operationId", UUID.randomUUID().toString())
            .put("action", "create").put("path", name).put("content", "<p>new</p>")
        return JSONObject(cards.submitCardWrite(request.toString())).getString("status")
    }

    private fun commitCreate(cards: CardRepository, name: String): String {
        val target = CardWriteTarget(cards.cardWriteScope(), null, name, null, null)
        return CardCommit(null, CardId.new(), {}, {}).save(cards, target, "<p>new</p>")
    }
}
