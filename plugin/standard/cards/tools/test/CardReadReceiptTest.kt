package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.prompt.PromptResource
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CardReadReceiptTest {
    @get:Rule val temp = TemporaryFolder()

    private val readForm = """{"card":"卡名"}"""
    private val sourceForm = """{"card":"卡名","do":{"source":true}}"""

    private class Fixture(folder: File) {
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
        val registry = ToolRegistry(listOf(tool))
        val spec: ToolSpec get() = registry.specs().single()
    }

    private fun cardBody() = "<!doctype html><html><head></head><body><p>原文段落</p></body></html>"

    @Test fun modelDeclarationShowsBothShortestReadFormsInsideTheRealSchema() {
        val fixture = Fixture(temp.newFolder("read-declaration"))
        val parameters = fixture.spec.toJson().getJSONObject("function")
            .getJSONObject("parameters").getJSONObject("properties")
        assertFalse("source 不能放在顶层", parameters.has("source"))
        val doField = parameters.getJSONObject("do")
        val doFields = doField.getJSONObject("properties")
        assertTrue("source 在 do 内声明", doFields.has("source"))
        val doDescription = doField.getString("description")
        assertTrue(doDescription, readForm in doDescription)
        assertTrue(doDescription, sourceForm in doDescription)
        val sourceDescription = doFields.getJSONObject("source").getString("description")
        assertTrue(sourceDescription, sourceForm in sourceDescription)
        assertFalse(sourceDescription, "单独传 true" in sourceDescription)
    }

    @Test fun wrongReadShapesGetTheShortestReadFormsAndLeaveTheCardUnchanged() {
        val fixture = Fixture(temp.newFolder("read-errors"))
        val id = fixture.cards.create("资料/说明", cardBody()).value
        val before = fixture.cards.document(id)
        val shapes = listOf(
            """{"card":"资料/说明","source":true}""",
            """{"card":"资料/说明","do":{}}""",
            """{"card":"资料/说明","target":"原文段落","text":"改文"}"""
        )
        for (arguments in shapes) {
            val result = fixture.registry.executeWithOutcome("card", arguments)
            assertEquals(arguments, "invalid_arguments", result.errorCode)
            assertEquals(arguments, ToolExecution.Status.FAILED, result.status)
            assertTrue(arguments + " => " + result.text, readForm in result.text)
            assertTrue(arguments + " => " + result.text, sourceForm in result.text)
            assertFalse(arguments + " => " + result.text, "单行原文" in result.text)
            assertEquals("失败的读卡调用不能改卡：$arguments", before, fixture.cards.document(id))
        }
    }

    @Test fun legalReadsAreUnchangedAndInvalidWritesStayStrictlyRejected() {
        val fixture = Fixture(temp.newFolder("read-legal"))
        val id = fixture.cards.create("资料/说明", cardBody()).value
        val before = fixture.cards.document(id)

        val direct = fixture.registry.executeWithOutcome("card", """{"card":"资料/说明"}""")
        assertEquals(direct.text, ToolExecution.Status.SUCCEEDED, direct.status)
        val directBody = JSONObject(direct.text)
        assertTrue("原文段落" in directBody.getString("source"))
        assertTrue(directBody.has("revision"))

        val source = fixture.registry.executeWithOutcome("card", """{"card":"资料/说明","do":{"source":true}}""")
        assertEquals(source.text, ToolExecution.Status.SUCCEEDED, source.status)
        assertTrue("原文段落" in JSONObject(source.text).getString("source"))

        for (arguments in listOf(
            """{"card":"资料/说明","do":{"target":"不存在","text":"改文"}}""",
            """{"card":"资料/说明","do":{"note":"单行原文","quote":"引文"}}""",
            """{"card":"资料/说明","do":{"source":true,"text":"改文"}}"""
        )) {
            val failed = fixture.registry.executeWithOutcome("card", arguments)
            assertEquals(arguments, "invalid_arguments", failed.errorCode)
            assertEquals(arguments, ToolExecution.Status.FAILED, failed.status)
            assertEquals("非法写入不能改卡：$arguments", before, fixture.cards.document(id))
        }
    }
}
