package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.runtime.api.card.CardLinks
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.prompt.PromptResource
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CardUndoTest {
    private class Fixture {
        val folder: File = Files.createTempDirectory("card-undo-").toFile()
        val cards = CardRepository(PersonalStore(JdbcLedger(File(folder, "personal.sqlite3"))), folder)
        private val settings = object : WorkspaceDirectoryGrants {
            override val agentDirectories = listOf(AgentDirectory(folder.path, WorkspacePermission.WRITE, projectId = "personal"))
        }
        private val privacy = PublicCardPrivacy({ "[]" }, emptyMap(), { "remove" })
        private val files = CardFileOperations(cards, File(folder, "exports"), privacy, CardExportRoutes.Host.WINDOWS,
            { _, _ -> "" }, { File(it) }, { _, _ -> false }, object : CardPageSlicer {
                override fun pageCount(file: File) = 1
                override fun slice(file: File, page: Int, heightPx: Int): ByteArray? = null
            })
        private val prompts = object : PromptCatalog {
            override fun resource(id: String) = PromptResource.text(id, "")
            override fun assistant(supplement: PromptResource?, canDelegate: Boolean) = emptyList<PromptResource>()
            override fun render(parts: List<PromptResource>, separator: String, body: (PromptResource) -> String) =
                parts.joinToString(separator, transform = body)
        }
        val tool = CardTool(cards, files, settings, null, prompts, folder, { it })
        fun close() = folder.deleteRecursively()
    }

    private fun card(body: String) = "<!doctype html><html><head></head><body>$body</body></html>"

    @Test fun assistantEditCanBeUndoneBackToTheChangedBlockOnly() {
        val f = Fixture()
        try {
            val id = f.cards.create("三段说明", card("<p>第一段</p><p>第二段原文</p><p>第三段</p>")).value
            val ref = f.cards.pointerRef(id, 2)!!
            assertEquals("已保存", f.tool.execute(JSONObject().put("card", id)
                .put("do", JSONObject().put("ref", ref).put("text", "第二段改短")).toString()))
            assertTrue(f.cards.read(id)!!.contains("第二段改短"))
            assertEquals("已撤销，恢复为改动前的内容", f.tool.execute(JSONObject().put("card", id)
                .put("do", JSONObject().put("undo", true)).toString()))
            assertEquals(card("<p>第一段</p><p>第二段原文</p><p>第三段</p>"), f.cards.document(id))
        } finally { f.close() }
    }

    @Test fun undoRefusesWhenTheCardChangedAgainAndKeepsTheOtherEdit() {
        val f = Fixture()
        try {
            val id = f.cards.create("三段说明", card("<p>第一段</p><p>第二段原文</p><p>第三段</p>")).value
            val ref = f.cards.pointerRef(id, 2)!!
            f.tool.execute(JSONObject().put("card", id)
                .put("do", JSONObject().put("ref", ref).put("text", "第二段改短")).toString())
            val other = card("<p>第一段</p><p>第二段改短</p><p>第三段：别处刚改过</p>")
            assertTrue(f.cards.save(id, other))
            val failure = assertThrows(com.mindtravel.reduction.runtime.loading.tool.ToolProblem::class.java) {
                f.tool.execute(JSONObject().put("card", id)
                    .put("do", JSONObject().put("undo", true)).toString())
            }
            assertEquals("version_conflict", failure.code)
            assertEquals(other, f.cards.document(id))
            assertEquals("changed", f.cards.undoState(id, f.cards.assistantUndoRecord(id)!!.getString("afterRevision")))
        } finally { f.close() }
    }

    @Test fun theSameUndoEntryAppearsOnlyOnce() {
        val revision = "a".repeat(64)
        val duplicates = listOf(CardLinks.undo("card-1", "卡片", revision), CardLinks.undo("card-1", "另一个名字", revision),
            CardLinks.undo("card-1", "卡片", "b".repeat(64)))
        assertEquals(2, CardLinks.distinctUndos(duplicates).size)
        assertEquals("卡片", CardLinks.distinctUndos(duplicates).first().title)
    }
}
