package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.lifecycleRevision
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.WorkflowPromptCards
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.prompt.PromptResource
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class CardRenameContractTest {
    private class Fixture {
        val folder: File = Files.createTempDirectory("card-rename-").toFile()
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
        val tool = CardTool(cards, files, settings, null, prompts, folder) { it }
        fun call(card: String, op: JSONObject) =
            tool.execute(JSONObject().put("card", card).put("do", op).toString())
        fun close() = folder.deleteRecursively()
    }

    private fun body(text: String) = "<!doctype html><html><body><p>$text</p></body></html>"
    private fun step(event: String, state: String, evidence: JSONObject) =
        JSONObject().put("event", event).put("state", state).put("evidence", evidence)

    @Test fun repositoryAndModelRenameFollowTheDocumentedStates() {
        val f = Fixture()
        try {
            val scenarios = JSONArray()

            val firstId = f.cards.create("原目录/甲", body("正文")).value
            val renamed = f.cards.rename(firstId, "归档/甲", f.cards.lifecycleRevision(firstId))
            assertEquals("renamed", renamed.status)
            assertEquals(firstId, renamed.cardId)
            assertEquals("原目录/甲", renamed.from)
            assertEquals("归档/甲", renamed.to)
            assertEquals(f.cards.lifecycleRevision(firstId), renamed.revision)
            assertEquals(body("正文"), f.cards.document(firstId))
            scenarios.put(JSONArray().put(step("RN01", "Renamed", JSONObject()
                .put("status", renamed.status).put("from", renamed.from).put("to", renamed.to)
                .put("cardId", renamed.cardId).put("stableId", firstId).put("bodyUnchanged", true))))

            val conflictId = f.cards.create("占用/乙", body("另一张")).value
            val occupied = f.cards.rename(firstId, "占用/乙", f.cards.lifecycleRevision(firstId))
            assertEquals("path_conflict", occupied.status)
            assertEquals(conflictId, occupied.existingCardId)
            assertEquals("占用/乙", occupied.existingPath)
            assertEquals("归档/甲", f.cards.pathOf(firstId))
            assertEquals(body("另一张"), f.cards.document(conflictId))
            scenarios.put(JSONArray().put(step("RN02", "Conflict", JSONObject()
                .put("status", occupied.status).put("occupiedId", conflictId)
                .put("existingCardId", occupied.existingCardId).put("existingPath", occupied.existingPath)
                .put("bothUnchanged", true))))

            val oldName = f.cards.rename("原目录/甲", "别处/甲", f.cards.lifecycleRevision(firstId))
            assertEquals("not_found", oldName.status)
            assertEquals("归档/甲", oldName.renamedTo)
            scenarios.put(JSONArray().put(step("RN03", "Missing", JSONObject()
                .put("status", oldName.status).put("renamedTo", oldName.renamedTo))))

            assertTrue(f.cards.writeProgramCard("程序/卡片", body("程序"), "程序写入"))
            val builtin = f.cards.rename("程序/卡片", "别处/程序")
            assertEquals("forbidden", builtin.status)
            assertTrue(builtin.reason.orEmpty().isNotBlank())
            assertTrue(f.cards.save("提示词/草稿/示例", body("草稿")))
            val promptId = f.cards.idOf("提示词/草稿/示例").value
            val prompt = f.cards.rename(promptId, "提示词/草稿/改名",
                f.cards.lifecycleRevision(promptId), WorkflowPromptCards.Writer.AGENT)
            assertEquals("forbidden", prompt.status)
            assertTrue(prompt.reason.orEmpty().contains("提示词"))
            assertEquals("提示词/草稿/示例", f.cards.pathOf(promptId))
            scenarios.put(JSONArray().put(step("RN04", "Forbidden", JSONObject()
                .put("status", builtin.status).put("reason", builtin.reason)
                .put("promptStatus", prompt.status))))

            val staleRevision = f.cards.lifecycleRevision(firstId)
            f.cards.rename(firstId, "归档/丙", staleRevision)
            val stale = f.cards.rename(firstId, "归档/丁", staleRevision)
            assertEquals("version_conflict", stale.status)
            assertEquals("归档/丙", f.cards.pathOf(firstId))
            scenarios.put(JSONArray().put(step("RN05", "Stale", JSONObject()
                .put("status", stale.status).put("unchanged", true))))

            val modelId = f.cards.create("模型/原卡", body("模型正文")).value
            val read = JSONObject(f.tool.execute(JSONObject().put("card", modelId).toString()))
            assertTrue(read.has("revision"))
            assertFalse("模型只拿一个版本凭证", read.has("lifecycleRevision"))
            val modelRename = JSONObject(f.call(modelId, JSONObject()
                .put("rename", "新卡名").put("revision", read.getString("revision"))))
            assertEquals("renamed", modelRename.getString("status"))
            assertEquals(modelId, modelRename.getString("id"))
            assertEquals("模型/新卡名", modelRename.getString("name"))
            assertEquals("模型/新卡名", f.cards.pathOf(modelId))
            assertEquals(body("模型正文"), f.cards.document(modelId))
            scenarios.put(JSONArray().put(step("RN06", "Renamed", JSONObject()
                .put("status", modelRename.getString("status")).put("cardId", modelRename.getString("id"))
                .put("stableId", modelId).put("usedReadRevision", true))))

            val moveRead = JSONObject(f.tool.execute(JSONObject().put("card", modelId).toString()))
            val folderMove = JSONObject(f.call(modelId, JSONObject()
                .put("moveFolder", "归档目录").put("revision", moveRead.getString("revision"))))
            assertEquals("renamed", folderMove.getString("status"))
            assertEquals(modelId, folderMove.getString("id"))
            assertEquals("归档目录/新卡名", folderMove.getString("name"))
            assertEquals("归档目录/新卡名", f.cards.pathOf(modelId))
            assertEquals(body("模型正文"), f.cards.document(modelId))
            scenarios.put(JSONArray().put(step("RN07", "Renamed", JSONObject()
                .put("status", folderMove.getString("status")).put("cardId", folderMove.getString("id"))
                .put("stableId", modelId).put("usedReadRevision", true))))

            val trace = File(f.folder, "rename-traces.json")
            trace.writeText(JSONObject().put("schema", 1).put("contract", "card-rename").put("scenarios", scenarios).toString())
            val root = generateSequence(File(".").absoluteFile) { it.parentFile }.first {
                File(it, "dev/checks/integration/application/card-rename.mjs").isFile
            }
            val output = File(f.folder, "rename-check.txt")
            val process = ProcessBuilder("node", File(root, "dev/checks/integration/application/card-rename.mjs").path, trace.path)
                .directory(root).redirectErrorStream(true).redirectOutput(output).start()
            try {
                assertTrue("Card rename state verification timed out", process.waitFor(60, TimeUnit.SECONDS))
                assertEquals(output.readText(), 0, process.exitValue())
                print(output.readText())
            } finally { process.destroyForcibly() }
        } finally { f.close() }
    }

    @Test fun modelRenameFailuresGiveTheReasonAndNextStep() {
        val f = Fixture()
        try {
            val id = f.cards.create("QA/甲", body("正文")).value
            val occupied = f.cards.create("QA/乙", body("占用")).value
            val revision = JSONObject(f.tool.execute(JSONObject().put("card", id).toString())).getString("revision")
            val failure = runCatching { f.call(id, JSONObject().put("rename", "乙").put("revision", revision)) }.exceptionOrNull()
            assertNotNull(failure)
            assertEquals("path_conflict", (failure as com.mindtravel.reduction.runtime.loading.tool.ToolProblem).code)
            assertTrue(failure.message.orEmpty().contains("重名"))
            assertTrue(failure.message.orEmpty().contains("QA/乙"))
            assertTrue(failure.message.orEmpty().contains(occupied))
            val stale = runCatching { f.call(id, JSONObject().put("rename", "丙").put("revision", "0".repeat(64))) }.exceptionOrNull()
            assertEquals("version_conflict", (stale as com.mindtravel.reduction.runtime.loading.tool.ToolProblem).code)
            assertTrue(stale.message.orEmpty().contains("重新读取"))
            assertEquals("QA/甲", f.cards.pathOf(id))
            // Old names point to the current name instead of pretending the card never existed.
            val renamed = JSONObject(f.call(id, JSONObject().put("rename", "丙").put("revision", revision)))
            assertEquals("renamed", renamed.getString("status"))
            val old = runCatching { f.call("QA/甲", JSONObject().put("source", true)) }.exceptionOrNull()
            assertEquals("not_found", (old as com.mindtravel.reduction.runtime.loading.tool.ToolProblem).code)
            assertTrue(old.message.orEmpty().contains("已改名为"))
            assertTrue(old.message.orEmpty().contains("QA/丙"))
            // The action contract uses one revision and an unambiguous folder field.
            val properties = JSONObject(f.tool.spec.toJson().toString())
                .getJSONObject("function").getJSONObject("parameters")
                .getJSONObject("properties").getJSONObject("do").getJSONObject("properties")
            assertTrue(properties.has("rename"))
            assertTrue(properties.has("moveFolder"))
            assertTrue(properties.has("revision"))
            val invalid = runCatching { f.call(id, JSONObject().put("rename", "目录/名字").put("revision", f.cards.lifecycleRevision(id))) }.exceptionOrNull()
            assertNotNull(invalid)
            assertTrue((invalid as com.mindtravel.reduction.runtime.loading.tool.ToolProblem).message.orEmpty().contains("moveFolder"))
        } finally { f.close() }
    }
}
