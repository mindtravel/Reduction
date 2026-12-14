package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.plugin.standard.cards.format.privacy.CardPrivacy
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SlideHtmlExportTest {
    @Test fun exportHtmlUsesTheUnifiedPublicPathAndRequiresPresentation() {
        val folder = Files.createTempDirectory("slide-html-export-").toFile()
        try {
            val cards = CardRepository(PersonalStore(JdbcLedger(File(folder, "personal.sqlite3"))), folder)
            val deck = "<!doctype html><html><body><script>const slides=[{\"draw\":\"node('主助手',1,2)\"}];</script></body></html>"
            cards.create("演示卡", "<!doctype html><html><body></body></html>")
            val ref = cards.attach("演示卡", "演示.html", "text/html", deck.byteInputStream())
            val changes = JSONArray().put(JSONObject().put("page", 1).put("index", 0)
                .put("original", "主助手").put("text", "总协调"))
            val cardBody = """<!doctype html><html><body><section data-card-attachment-block data-slides data-changes='$changes'><a data-asset="a_${ref.id.value}">演示.html</a></section><card-private><p>仅作者可见</p></card-private></body></html>"""
            assertTrue(cards.save("演示卡", cardBody))
            cards.create("普通卡", "<!doctype html><html><body><p>没有演示</p></body></html>")

            var selected = "remove"
            val privacy = PublicCardPrivacy(
                { """[{"id":"remove","default":true,"exclusiveGroup":"public-card","projection":"remove"},{"id":"block","exclusiveGroup":"public-card","projection":"block"}]""" },
                mapOf("remove" to { source -> CardPrivacy.projectHtml(source) },
                    "block" to { source -> CardPrivacy.projectHtml(source, true) }),
                { selected })
            val exports = File(folder, "exports")
            val requests = mutableListOf<JSONObject>()
            val runCardScript: (String, JSONObject) -> String = { script, request ->
                assertEquals("files.py", script)
                requests += JSONObject(request.toString())
                val slide = request.getJSONObject("slide")
                val artifact = File(request.getString("exports"), "output-${requests.size}.html")
                val original = File(request.getJSONArray("attachments").getJSONObject(0).getString("path")).readText()
                artifact.writeText(original + "\n<!--" + slide.getJSONArray("changes") + "-->")
                JSONObject.quote(artifact.absolutePath)
            }
            val files = CardFileOperations(cards, exports, privacy, CardExportRoutes.Host.WINDOWS,
                runCardScript, { File(it) }, { _, _ -> false }, object : CardPageSlicer {
                    override fun pageCount(file: File) = 1
                    override fun slice(file: File, page: Int, heightPx: Int): ByteArray? = null
                })

            val saved = files.exportFromDesktop("演示卡", "html") { false }
            assertTrue(saved is CardExportResult.Saved)
            val file = (saved as CardExportResult.Saved).file
            assertTrue(file.isFile)
            assertTrue(file.readText().contains("总协调"))
            val first = requests.single()
            assertEquals("html", first.getString("format"))
            assertEquals(ref.id.value, first.getJSONObject("slide").getString("id"))
            assertEquals(changes.toString(), first.getJSONObject("slide").getJSONArray("changes").toString())
            assertFalse(first.getString("text").contains("仅作者可见"))

            val grants = object : WorkspaceDirectoryGrants {
                override val agentDirectories: List<AgentDirectory> = emptyList()
            }
            val viaTool = files.tool(grants).execute(JSONObject().put("card", "演示卡")
                .put("action", "export").put("format", "html").toString())
            assertTrue(viaTool.contains(".html"))
            assertEquals(2, requests.size)
            assertEquals(first.getJSONObject("slide").toString(), requests.last().getJSONObject("slide").toString())
            assertEquals(first.getJSONArray("attachments").toString(), requests.last().getJSONArray("attachments").toString())

            val beforePlain = requests.size
            val plain = runCatching { files.exportFromDesktop("普通卡", "html") { false } }
            assertTrue(plain.isFailure)
            assertTrue(plain.exceptionOrNull()!!.message!!.contains("没有演示附件"))
            assertEquals(beforePlain, requests.size)

            selected = "block"
            val count = exports.listFiles().orEmpty().size
            val blocked = runCatching { files.exportFromDesktop("演示卡", "html") { false } }
            assertTrue(blocked.isFailure)
            assertEquals(beforePlain, requests.size)
            assertEquals(count, exports.listFiles().orEmpty().size)
            val blockedTool = runCatching {
                files.tool(grants).execute(JSONObject().put("card", "演示卡")
                    .put("action", "export").put("format", "html").toString())
            }
            assertTrue(blockedTool.isFailure)

            selected = "remove"
            cards.save("演示卡", cardBody.replace("<section", "<card-private><section")
                .replace("</section>", "</section></card-private>"))
            assertTrue(runCatching { files.exportFromDesktop("演示卡", "html") { false } }.isFailure)
        } finally {
            folder.deleteRecursively()
        }
    }
}
