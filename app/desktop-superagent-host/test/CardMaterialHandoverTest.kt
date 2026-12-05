package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopsuperagent.superagent.CardMaterialHandover
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.skill.PromptPack
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.ManagedCardOperations
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.plugin.tool.workspace.FrozenMaterialReader
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceSourceMounts
import com.mindtravel.reduction.runtime.platform.PlatformPaths
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** In-memory handover from a non-personal worker to personal, without a real installer or model. */
class CardMaterialHandoverTest {
    @get:Rule val temporary = TemporaryFolder()

    private val libraryId = "library"
    private val messageId = "user-message"
    private val sourceWorkspace = "research"

    private class Fixture(root: File, project: String, grant: WorkspaceGrant,
                          deliver: (String, String) -> JSONObject) {
        val cards = CardRepository(PersonalStore(JdbcLedger(File(root, "work.sqlite3"))), File(root, "cards"))
        private val settings = object : WorkspaceDirectoryGrants {
            override val agentDirectories = listOf(AgentDirectory(root.path, true, projectId = project))
        }
        private val mounts = object : WorkspaceSourceMounts {
            override fun folderNames() = emptyList<String>()
            override fun resolve(folder: String, relative: String, settings: WorkspaceDirectoryGrants) = File(root, relative)
        }
        private val policy = WorkspaceCardPolicy(PlatformPaths { File(it) }, project, root, { settings }, mounts, emptyList()) { grant }
        private val catalog = WorkspaceTools({ grant }) {}
        private val operations = ManagedCardOperations({ cards }, policy, PromptPack, deliver)

        init {
            operations.register(catalog, { error("handover does not open a CardTool") }, { "operation" }, { _, _ -> }, { _, _ -> })
        }

        fun call(args: JSONObject) = catalog.invokeWithOutcome("card", args)
    }

    private fun handover(root: File) = CardMaterialHandover(File(root, "card-handovers"))

    private fun handoverArguments(name: String, text: String) = JSONObject().put("do", JSONObject()
        .put("action", "card.handover").put("name", name).put("text", text))

    @Test fun tc01TheHandoverWritesNoCardAndReturnsTheMaterialIdentity() {
        val root = temporary.newFolder("tc01")
        val store = handover(root)
        val fixture = Fixture(root, sourceWorkspace, WorkspaceGrant(card = setOf("read", "deliver"))) { name, text ->
            val entry = store.record(libraryId, messageId, sourceWorkspace, name, text)
            JSONObject().put("status", "material").put("name", entry.name).put("sha256", entry.sha256)
                .put("sourceWorkspace", entry.sourceWorkspace)
        }
        val before = fixture.cards.list().map { it.id }

        val result = fixture.call(handoverArguments("实验室/整理", "完整正文\n第二行"))
        val delivered = JSONObject(result.text)

        assertEquals(before, fixture.cards.list().map { it.id })
        assertTrue(fixture.cards.list().isEmpty())
        assertEquals("实验室/整理", delivered.getString("name"))
        assertEquals(sourceWorkspace, delivered.getString("sourceWorkspace"))
        assertEquals(64, delivered.getString("sha256").length)
        val entry = store.find(libraryId, messageId).single()
        assertEquals("完整正文\n第二行", File(root, "card-handovers/objects/" + entry.sha256).readText())
    }

    @Test fun tc02PersonalReadsTheSameBytesAndTheSourceOriginal() {
        val root = temporary.newFolder("tc02")
        val store = handover(root)
        val text = "正文 📎\n第二行"
        val entry = store.record(libraryId, messageId, sourceWorkspace, "实验室/整理", text)

        val objects = File(root, "personal-state/originals").apply { mkdirs() }
        store.ensureObject(entry, objects)
        val selection = JSONObject().put("sources", JSONArray().put(JSONObject()
            .put("path", entry.title).put("sha256", entry.sha256).put("originalSize", entry.size)))
        val originals = TaskOriginals(objects, File(root, "personal-state"))
        val reader = FrozenMaterialReader(originals, selection, {})

        val listing = JSONArray(reader.read(JSONObject()))
        assertEquals(1, listing.length())
        val row = listing.getJSONObject(0)
        assertEquals(entry.sha256, row.getString("sha256"))
        assertEquals(entry.size, row.getLong("size"))
        val page = JSONObject(reader.read(JSONObject().put("index", 0)))
        assertEquals(text, page.getString("text"))
        assertEquals(entry.sha256, page.getString("sha256"))
        assertEquals(sourceWorkspace, entry.sourceWorkspace)
        assertEquals(messageId, entry.messageId)
    }

    @Test fun tc03MissingNameOrTextCreatesNoMaterialAndNoWork() {
        val root = temporary.newFolder("tc03")
        val store = handover(root)
        var submissions = 0
        val fixture = Fixture(root, sourceWorkspace, WorkspaceGrant(card = setOf("read", "deliver"))) { name, text ->
            submissions++
            val entry = store.record(libraryId, messageId, sourceWorkspace, name, text)
            JSONObject().put("sha256", entry.sha256)
        }

        val missingName = runCatching { fixture.call(handoverArguments("   ", "正文")) }.exceptionOrNull()
        assertTrue(missingName is ToolProblem && missingName.code == "invalid_arguments" &&
            missingName.message.orEmpty().contains("建议卡名"))
        val missingText = runCatching { fixture.call(handoverArguments("实验室/整理", "  ")) }.exceptionOrNull()
        assertTrue(missingText is ToolProblem && missingText.code == "invalid_arguments" &&
            missingText.message.orEmpty().contains("卡片正文"))

        assertEquals(0, submissions)
        assertTrue(store.find(libraryId, messageId).isEmpty())
        assertTrue(fixture.cards.list().isEmpty())
    }

    @Test fun tc04PersonalWritesTheCardAndTheSourceStaysRecorded() {
        val root = temporary.newFolder("tc04")
        val store = handover(root)
        val material = store.record(libraryId, messageId, sourceWorkspace, "QA/整理", "正文内容")
        val personal = Fixture(root, "personal", WorkspaceGrant(personal = true, card = setOf("read", "edit", "deliver")),
            { _, _ -> JSONObject() })
        val card = personal.cards.create("QA/整理", "正文内容")

        assertEquals("QA/整理", personal.cards.findCards("QA/整理").single().name)
        assertFalse(personal.cards.list().isEmpty())
        assertEquals(sourceWorkspace, material.sourceWorkspace)
        assertEquals(sourceWorkspace, store.find(libraryId, messageId).single().sourceWorkspace)
    }

    @Test fun tc05TheAssistantReadsTheNewCard() {
        val root = temporary.newFolder("tc05")
        val store = handover(root)
        val text = "第一段\n第二段"
        store.record(libraryId, messageId, sourceWorkspace, "QA/整理", text)
        val personal = Fixture(root, "personal", WorkspaceGrant(personal = true, card = setOf("read", "edit", "deliver")),
            { _, _ -> JSONObject() })
        personal.cards.create("QA/整理", text)

        val read = CardReadTools({ personal.cards }).tools().single { it.spec.name == "read_card" }
        val answer = JSONObject(read.execute(JSONObject().put("card_ref", "QA/整理").toString()))

        assertEquals("found", answer.getString("status"))
        assertEquals("QA/整理", answer.getJSONObject("card").getString("name"))
        assertTrue(answer.getString("text").contains(text))
    }
}
