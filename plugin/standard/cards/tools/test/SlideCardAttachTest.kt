package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.format.CardDeliveryEvidence
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.prompt.PromptResource
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SlideCardAttachTest {
    @Test
    fun attachingASlideHtmlDeckInsertsTheBlockAndPassesDeliveryCheck() {
        val folder = Files.createTempDirectory("slide-card-attach-").toFile()
        try {
            val cards = CardRepository(PersonalStore(JdbcLedger(File(folder, "personal.sqlite3"))), folder)
            cards.create("演示卡", "<!doctype html><html><body><p>咖啡介绍</p></body></html>")
            val deck = File(folder, "deck.html").apply {
                writeText("<!doctype html><html><body>\n" +
                    "<script>\nconst slides=[{\"draw\":\"node('咖啡',1,2)\"},{\"draw\":\"node('结束',1,2)\"}];\n</script>\n" +
                    "<script type=\"application/json\" id=\"card-pages\">{\"drawings\":[\"<svg><text data-slot='0'>咖啡</text></svg>\",\"<svg><text data-slot='0'>结束</text></svg>\"]}</script>\n" +
                    "</body></html>")
            }
            val settings = object : WorkspaceDirectoryGrants {
                override val agentDirectories = listOf(AgentDirectory(folder.path, WorkspacePermission.WRITE, projectId = "personal"))
            }
            val privacy = PublicCardPrivacy({ "[]" }, emptyMap(), { "remove" })
            val files = CardFileOperations(cards, File(folder, "exports"), privacy, CardExportRoutes.Host.WINDOWS,
                { _, _ -> "" }, { File(it) }, { _, _ -> false }, object : CardPageSlicer {
                    override fun pageCount(file: File) = 1
                    override fun slice(file: File, page: Int, heightPx: Int): ByteArray? = null
                })
            val prompts = object : PromptCatalog {
                override fun resource(id: String) = PromptResource.text(id, "")
                override fun assistant(supplement: PromptResource?, canDelegate: Boolean) = emptyList<PromptResource>()
                override fun render(parts: List<PromptResource>, separator: String, body: (PromptResource) -> String) =
                    parts.joinToString(separator, transform = body)
            }
            val tool = CardTool(cards, files, settings, null, prompts, folder, { it })
            val result = tool.execute(JSONObject().put("card", "演示卡")
                .put("do", JSONObject().put("attach", deck.path).put("revision", cards.lifecycleRevision("演示卡"))).toString())
            assertEquals("已挂载", result)
            val card = Card(id = CardId(cards.idOf("演示卡").value), title = "演示卡",
                document = cards.document("演示卡").orEmpty(), attachments = cards.listAttachments("演示卡"))
            assertTrue("演示块没有写入正文：${card.document}",
                card.document.contains("data-slides") && card.document.contains("a_${card.attachments.single().id.value}"))
            assertTrue("挂载的演示卡没有通过 slides 校验",
                CardDeliveryEvidence.SLIDES.matches(card) { cards.openOriginal(it) })
            assertTrue(CardDeliveryEvidence.SLIDES.missing.contains("const slides"))
            assertTrue(CardDeliveryEvidence.SLIDES.missing.contains("card-pages"))
            assertTrue(tool.help(JSONObject().put("help", true)).contains("const slides"))
        } finally {
            folder.deleteRecursively()
        }
    }
}
