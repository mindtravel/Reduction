package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.WorkflowPromptCards
import com.mindtravel.reduction.runtime.api.card.ManagedCardRequest
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.prompt.PromptResource
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceSourceMounts
import com.mindtravel.reduction.runtime.platform.PlatformPaths
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.ManagedCardOperations
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * Organizing cards does not grant permission to rewrite prompt content.
 * Both directions keep the ordinary card IDs, revisions and program-card guards.
 */
class PromptCardAccessTest {
    private val formal = "提示词/工作流/work"
    private val draft = "提示词/草稿/example"

    private fun cards(): CardRepository {
        val directory = Files.createTempDirectory("prompt-card-access-").toFile()
        return CardRepository(PersonalStore(JdbcLedger(File(directory, "personal.sqlite3"))), directory)
    }

    private fun editorWrite(cards: CardRepository, id: String, action: String, target: String): JSONObject {
        val snapshot = JSONObject(cards.cardEditorSnapshot(id))
        val request = JSONObject().put("scope", snapshot.getString("scope"))
            .put("operationId", UUID.randomUUID().toString())
            .put("action", action)
            .put("cardId", id)
            .put("revision", snapshot.getString("revision"))
            .put("path", target)
        return JSONObject(cards.submitCardWrite(request.toString()))
    }

    private fun agentOperations(cards: CardRepository,
                                writer: WorkflowPromptCards.Writer = WorkflowPromptCards.Writer.AGENT): ManagedCardOperations {
        val root = Files.createTempDirectory("prompt-card-agent-").toFile()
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
        return ManagedCardOperations({ cards }, policy, prompts, writer)
    }

    private fun move(cards: CardRepository, reference: String, target: String,
                     writer: WorkflowPromptCards.Writer = WorkflowPromptCards.Writer.AGENT) {
        val revision = cards.lifecycleRevision(reference)
        val op = JSONObject().put("action", "card.move").put("to", target).put("revision", revision)
        val request = requireNotNull(ManagedCardRequest.parse(JSONObject().put("card", reference).put("do", op), op))
        agentOperations(cards, writer).execute(request, UUID.randomUUID().toString())
    }

    @Test fun theUserMovesAFormalPromptCard() {
        val cards = cards()
        val id = cards.save(formal, "<p>prompt</p>").let { assertTrue(it); cards.idOf(formal).value }
        val moved = editorWrite(cards, id, "move", "提示词/工作流/moved")
        assertEquals("moved", moved.getString("status"))
        assertEquals("提示词/工作流/moved", cards.pathOf(id))
        assertEquals(id, cards.idOf("提示词/工作流/moved").value)
    }

    @Test fun aUserSourceMoveThroughManagedOperationsIsAllowed() {
        val cards = cards()
        assertTrue(cards.save(formal, "prompt"))
        val id = cards.idOf(formal).value
        move(cards, formal, "提示词/工作流/moved", WorkflowPromptCards.Writer.USER)
        assertEquals("提示词/工作流/moved", cards.pathOf(id))
    }

    @Test fun theUserRenamesADraftPromptCard() {
        val cards = cards()
        assertTrue(cards.save(draft, "draft"))
        val id = cards.idOf(draft).value
        assertEquals("renamed", cards.rename(id, "提示词/草稿/renamed").status)
        assertEquals("提示词/草稿/renamed", cards.pathOf(id))
        assertEquals("draft", cards.read(id))
    }

    @Test fun moveChecksTheGrantAndRevisionRegardlessOfPromptPath() {
        val cards = cards()
        assertTrue(cards.save(formal, "prompt"))
        val id = cards.idOf(formal).value
        val stale = cards.lifecycleRevision(id)
        move(cards, formal, "归档/旧版")
        assertEquals("CL01", "归档/旧版", cards.pathOf(id))
        move(cards, id, draft)
        assertEquals("CL01", draft, cards.pathOf(id))
        val op = JSONObject().put("action", "card.delete").put("revision", stale)
        val request = requireNotNull(ManagedCardRequest.parse(JSONObject().put("card", id), op))
        assertTrue("CL04", runCatching { agentOperations(cards).execute(request, UUID.randomUUID().toString()) }.isFailure)
        assertEquals(draft, cards.pathOf(id))
        assertEquals("prompt", cards.read(id))
    }

    @Test fun deleteReplayAndRestorePreservePromptCardIdentity() {
        for (path in listOf(formal, draft, "提示词/自建/示例")) {
            val cards = cards()
            assertTrue(cards.save(path, "original"))
            val id = cards.idOf(path).value
            val tool = agentOperations(cards)
            fun execute(op: JSONObject, key: String = UUID.randomUUID().toString()): JSONObject {
                val args = JSONObject().put("do", op)
                if (op.getString("action") != "card.restore") args.put("card", id)
                tool.authorize(args, key)
                return JSONObject(tool.execute(requireNotNull(ManagedCardRequest.parse(args, op)), key).text)
            }
            val key = UUID.randomUUID().toString()
            val delete = JSONObject().put("action", "card.delete").put("revision", cards.lifecycleRevision(id))
            val trash = execute(delete, key).getString("trashId")
            assertNull("CL02", cards.read(id))
            assertEquals(trash, execute(delete, key).getString("trashId"))
            fun restore(receipt: String) = execute(JSONObject().put("action", "card.restore").put("trashId", receipt))
            assertTrue("CL05", runCatching { restore("unknown") }.isFailure)
            assertNull(cards.read(id))
            restore(trash)
            assertEquals("CL03", path, cards.pathOf(id))
            assertEquals("original", cards.read(id))
        }
    }

    @Test fun programCardsStayReadOnlyForEveryEntryPoint() {
        val cards = cards()
        cards.publishTaskLedger("<p>ledger</p>", "系统账本")
        assertFalse(cards.save(CardRepository.TASK_LEDGER_ID, "overwritten"))
        assertEquals("forbidden", cards.rename(CardRepository.TASK_LEDGER_ID, "别处/ledger").status)
        assertFalse(cards.delete(CardRepository.TASK_LEDGER_ID))
        assertEquals("<p>ledger</p>", cards.read(CardRepository.TASK_LEDGER_ID))
    }
}
