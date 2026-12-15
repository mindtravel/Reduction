package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.lifecycleRevision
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
import org.junit.Assert.assertFalse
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
            assertTrue(f.cards.availableUndos(listOf(CardLinks.undo(id, "三段说明",
                f.cards.assistantUndoRecord(id)!!.getString("beforeRevision")))).isEmpty())
        } finally { f.close() }
    }

    @Test fun twoEditsInOneReplyUndoBackToBeforeTheReply() {
        val f = Fixture()
        try {
            val original = card("<p>第一段</p><p>第二段原文</p><p>第三段</p>")
            val id = f.cards.create("三段说明", original).value
            val before = f.cards.lifecycleRevision(id)
            val ref = f.cards.pointerRef(id, 2)!!
            f.tool.execute(JSONObject().put("card", id)
                .put("do", JSONObject().put("ref", ref).put("text", "第二段改短")).toString())
            val nextRef = f.cards.pointerRef(id, 2)!!
            f.tool.execute(JSONObject().put("card", id)
                .put("do", JSONObject().put("ref", nextRef).put("text", "第二段再改")).toString())
            val record = requireNotNull(f.cards.assistantUndoRecord(id))
            assertEquals(before, record.getString("beforeRevision"))
            assertEquals(1, f.cards.availableUndos(listOf(CardLinks.undo(id, "三段说明", before))).size)
            assertEquals("已撤销，恢复为改动前的内容", f.tool.execute(JSONObject().put("card", id)
                .put("do", JSONObject().put("undo", true)).toString()))
            assertEquals(original, f.cards.document(id))
            assertTrue(f.cards.availableUndos(listOf(CardLinks.undo(id, "三段说明", before))).isEmpty())
        } finally { f.close() }
    }

    @Test fun twoRepliesEachKeepOneUndoButOnlyTheNewestIsAvailable() {
        val f = Fixture()
        try {
            val original = card("<p>原文</p>")
            val id = f.cards.create("卡片", original).value
            val first = f.cards.resolve(id)!!
            val edited = card("<p>第一次改</p>")
            assertTrue(f.cards.save(id, edited))
            val second = f.cards.resolve(id)!!
            f.cards.recordAssistantUndo(first, second, "reply-1")
            val latest = card("<p>第二次改</p>")
            assertTrue(f.cards.save(id, latest))
            val third = f.cards.resolve(id)!!
            f.cards.recordAssistantUndo(second, third, "reply-2")
            val firstUndo = CardLinks.undo(id, "卡片", first.lifecycleRevision())
            val secondUndo = CardLinks.undo(id, "卡片", second.lifecycleRevision())
            assertEquals(listOf(secondUndo), f.cards.availableUndos(listOf(firstUndo, secondUndo)))
            val receipt = JSONObject(f.cards.undoCard(JSONObject().put("cardId", id)
                .put("beforeRevision", second.lifecycleRevision())
                .put("operationId", java.util.UUID.randomUUID().toString()).toString()))
            assertEquals("saved", receipt.getString("status"))
            assertEquals(edited, f.cards.document(id))
        } finally { f.close() }
    }

    @Test fun theSameUndoEntryAppearsOnlyOnce() {
        val revision = "a".repeat(64)
        val duplicates = listOf(CardLinks.undo("card-1", "卡片", revision), CardLinks.undo("card-1", "另一个名字", revision),
            CardLinks.undo("card-1", "卡片", "b".repeat(64)))
        assertEquals(1, CardLinks.distinctUndos(duplicates).size)
        assertEquals("卡片", CardLinks.distinctUndos(duplicates).first().title)
    }
}
