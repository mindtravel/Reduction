package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.PersonalBaseline
import com.mindtravel.reduction.data.sync.PersonalMerge
import com.mindtravel.reduction.plugin.standard.cards.CardChangeSource
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.ManagedCardOperations
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.runtime.api.card.ManagedCardRequest
import com.mindtravel.reduction.runtime.api.materials.CardId
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.prompt.PromptResource
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceSourceMounts
import com.mindtravel.reduction.runtime.platform.PlatformPaths
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** One task's card changes form one batch; undoing it never overwrites a card changed afterwards. */
class CardBatchUndoTest {
    private val library = LibraryId.new()
    private val task = "ticket-1"
    private val key = CardRepository.taskBatchKey(task)
    private val worker = CardChangeSource.assistant("整理笔记")

    private fun store(): PersonalStore {
        val directory = Files.createTempDirectory("card-batch-").toFile()
        return PersonalStore(JdbcLedger(File(directory, "personal.sqlite3")), library)
    }
    private fun cards(store: PersonalStore = store()) = CardRepository(store, Files.createTempDirectory("card-batch-cache-").toFile())

    private fun operations(cards: CardRepository): ManagedCardOperations {
        val root = Files.createTempDirectory("card-batch-agent-").toFile()
        val settings = object : WorkspaceDirectoryGrants {
            override val agentDirectories = listOf(AgentDirectory(root.path, WorkspacePermission.WRITE, projectId = "personal"))
        }
        val mounts = object : WorkspaceSourceMounts {
            override fun folderNames() = emptyList<String>()
            override fun resolve(folder: String, relative: String, settings: WorkspaceDirectoryGrants) = File(root, relative)
        }
        val grant = WorkspaceGrant(personal = true, card = setOf("read", "edit", "deliver"))
        val policy = WorkspaceCardPolicy(PlatformPaths { File(it) }, "personal", root, { settings }, mounts, emptyList(), { grant })
        val prompts = object : PromptCatalog {
            override fun resource(id: String) = PromptResource.text(id, "")
            override fun assistant(supplement: PromptResource?, canDelegate: Boolean) = emptyList<PromptResource>()
            override fun render(parts: List<PromptResource>, separator: String, body: (PromptResource) -> String) =
                parts.joinToString(separator, transform = body)
        }
        return ManagedCardOperations({ cards }, policy, prompts, batchKey = { key })
    }

    private fun lifecycle(cards: CardRepository, id: String, op: JSONObject) {
        val args = JSONObject().put("card", id).put("do", op.put("revision", cards.lifecycleRevision(id)))
        val operationId = UUID.randomUUID().toString()
        val tool = operations(cards)
        tool.authorize(args, operationId)
        tool.execute(requireNotNull(ManagedCardRequest.parse(args, op)), operationId)
    }

    /** What the worker's card tool does for an edit: the change, then its before and after versions. */
    private fun edit(cards: CardRepository, id: String, text: String) {
        val before = cards.cardTransaction { card(CardId(id)) }
        assertTrue(cards.save(id, text))
        cards.recordBatchChange(key, worker, before, cards.cardTransaction { card(CardId(id)) })
    }

    private fun undo(cards: CardRepository) = JSONObject(cards.undoCard(JSONObject().put("taskId", task).toString()))
    private fun preview(cards: CardRepository) =
        JSONObject(cards.undoCard(JSONObject().put("taskId", task).put("preview", true).toString()))

    @Test fun oneTaskBatchUndoesEditsCreationsMovesAndDeletesTogether() {
        val cards = cards()
        val edited = cards.create("笔记/甲", "甲原文").value
        val moved = cards.create("笔记/乙", "乙").value
        val deleted = cards.create("笔记/丙", "丙").value
        edit(cards, edited, "甲第一次改")
        edit(cards, edited, "甲第二次改")
        val created = cards.create("笔记/丁", "新卡").value
        cards.recordBatchChange(key, worker, null, cards.cardTransaction { card(CardId(created)) })
        lifecycle(cards, moved, JSONObject().put("action", "card.move").put("to", "归档/乙"))
        lifecycle(cards, deleted, JSONObject().put("action", "card.delete"))
        assertEquals("归档/乙", cards.pathOf(moved))
        assertNull(cards.read(deleted))

        val batch = preview(cards)
        assertEquals(cards.cardBatchId(key), batch.getString("id"))
        assertEquals("assistant", batch.getJSONObject("source").getString("kind"))
        assertEquals(4, batch.getJSONArray("cards").length())
        assertTrue((0 until 4).all { batch.getJSONArray("cards").getJSONObject(it).getString("state") == "available" })

        val result = undo(cards)
        assertEquals("undone", result.getString("status"))
        assertEquals(4, result.getJSONArray("undone").length())
        assertEquals("甲原文", cards.read(edited))
        assertEquals("笔记/乙", cards.pathOf(moved))
        assertEquals("丙", cards.read(deleted))
        assertNull("a card the task created goes to the recycle bin", cards.read(created))
        assertTrue(cards.cardTransaction { trashIndex().any { it.cardId.value == created } })
        assertEquals("nothing is undone twice", 0, undo(cards).getJSONArray("undone").length())
    }

    @Test fun aCardChangedAfterTheBatchIsSkippedAndReported() {
        val cards = cards()
        val kept = cards.create("笔记/甲", "甲原文").value
        val later = cards.create("笔记/乙", "乙原文").value
        edit(cards, kept, "甲任务改")
        edit(cards, later, "乙任务改")
        assertTrue(cards.save(later, "乙用户后来改"))
        assertEquals("changed", preview(cards).getJSONArray("cards").getJSONObject(1).getString("state"))

        val result = undo(cards)
        assertEquals("partial", result.getString("status"))
        assertEquals("甲原文", cards.read(kept))
        assertEquals("乙用户后来改", cards.read(later))
        val skipped = result.getJSONArray("skipped").getJSONObject(0)
        assertEquals(later, skipped.getString("cardId"))
        assertEquals("changed", skipped.getString("reason"))
        assertEquals("skipped", undo(cards).getString("status"))
    }

    @Test fun aUserEditBetweenTwoTaskEditsIsNeverUndone() {
        val cards = cards()
        val id = cards.create("笔记/甲", "原文").value
        edit(cards, id, "任务一改")
        assertTrue(cards.save(id, "用户改"))
        edit(cards, id, "任务二改")
        assertEquals("undone", undo(cards).getString("status"))
        assertEquals("用户改", cards.read(id))
    }

    @Test fun aBatchSyncsAndSkipsWhatTheOtherDeviceChangedLater() {
        val desktopStore = store()
        val phoneStore = store()
        val desktop = cards(desktopStore)
        val phone = cards(phoneStore)
        val a = desktop.create("笔记/甲", "甲原文").value
        val b = desktop.create("笔记/乙", "乙原文").value
        var base = PersonalBaseline.from(phoneStore.snapshot())
        fun sync() {
            val merged = PersonalMerge.merge(base, desktopStore.snapshot(), phoneStore.snapshot())
            desktopStore.transaction { replace(merged) }
            phoneStore.transaction { replace(merged) }
            base = PersonalBaseline.from(merged)
        }
        sync()
        edit(desktop, a, "甲任务改")
        edit(desktop, b, "乙任务改")
        sync()
        assertEquals("the phone sees the same batch", preview(desktop).toString(), preview(phone).toString())
        assertTrue(phone.save(b, "乙手机改"))
        sync()

        val result = undo(desktop)
        assertEquals("partial", result.getString("status"))
        assertEquals("甲原文", desktop.read(a))
        assertEquals("乙手机改", desktop.read(b))
        sync()
        assertEquals("甲原文", phone.read(a))
        assertEquals("undone", preview(phone).getJSONArray("cards").getJSONObject(0).getString("state"))
        assertEquals("changed", preview(phone).getJSONArray("cards").getJSONObject(1).getString("state"))
    }

    @Test fun anOrganizerSourceIsAKnownChangeSource() {
        val source = CardChangeSource.organizer("夜间整理")
        assertEquals(source, CardChangeSource.fromJson(source.toJson()))
    }
}
