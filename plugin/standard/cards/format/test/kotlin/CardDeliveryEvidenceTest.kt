package com.mindtravel.reduction.plugin.standard.cards.format

import com.mindtravel.reduction.runtime.api.materials.*
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class CardDeliveryEvidenceTest {
    private val cases = JSONObject(sharedCasesFile().readText()).also { assertEquals(1, it.getInt("schema")) }
    private fun sharedCasesFile(): File {
        val relative = "plugin/standard/cards/format/test/resources/com/mindtravel/reduction/plugin/standard/cards/format/card-format-cases.json"
        return generateSequence(File(".").absoluteFile) { it.parentFile }.first { File(it, relative).isFile }
            .resolve(relative)
    }
    private fun slideHtml(id: String): JSONObject = (0 until cases.getJSONArray("slides").length())
        .map { cases.getJSONArray("slides").getJSONObject(it) }.single { it.getString("id") == id }

    private fun slideMatches(html: String, corrupted: Boolean = false): Boolean {
        val id = AttachmentId.new()
        val bytes = html.toByteArray()
        val ref = AttachmentRef(id, "deck.html", "text/html", BlobHash.of(bytes))
        val body = """<section data-slides><a data-asset="a_${id.value}">演示</a></section>"""
        return CardDeliveryEvidence.SLIDES.matches(Card(id = CardId.new(), title = "样例", document = body, attachments = listOf(ref))) {
            if (corrupted) byteArrayOf().inputStream() else bytes.inputStream()
        }
    }

    @Test fun sharedCasesDriveBothFormatsAndDeliveredCards() {
        val evidence = JSONArray()
        val slides = cases.getJSONArray("slides")
        for (index in 0 until slides.length()) {
            val case = slides.getJSONObject(index)
            assertEquals("card-format-cases.json ${case.getString("id")}",
                case.getBoolean("valid"), slideMatches(case.getString("html")))
        }
        val layout = cases.getJSONArray("layout")
        for (index in 0 until layout.length()) {
            val case = layout.getJSONObject(index)
            val block = case.getJSONObject("block")
            val box = block.optJSONArray("box") ?: JSONArray()
            val masks = block.optJSONArray("masks") ?: JSONArray()
            val size = (block.opt("size") as? Number)?.toDouble() ?: Double.NaN
            assertEquals("card-format-cases.json ${case.getString("id")}",
                case.getBoolean("valid"), validLayoutBlock(block.optString("text"), box, masks, size))
        }
        assertFalse(slideMatches(slideHtml("SL01").getString("html"), corrupted = true))

        val pdf = ByteArrayOutputStream().also { stream ->
            PDDocument().use { doc ->
                repeat(2) {
                    val page = PDPage()
                    doc.addPage(page)
                    PDPageContentStream(doc, page).use { it.addRect(1f, 1f, 20f, 20f); it.fill() }
                }
                doc.save(stream)
            }
        }.toByteArray()
        val id = AttachmentId.new()
        fun paperCard(body: String): Card {
            val ref = AttachmentRef(id, "paper.pdf", "application/pdf", BlobHash.of(pdf))
            return Card(CardId.new(), "论文", document = body, attachments = listOf(ref))
        }
        fun paperMatches(body: String): Boolean = CardDeliveryEvidence.PAPER.matches(paperCard(body)) { pdf.inputStream() }
        val translation = """<p data-pdf-box="[0,0,0.5,0.5]" data-pdf-masks="[]" data-pdf-size="0.1">译文</p>"""
        val paper = """<section data-pdf-group="g"><p data-pdf-version><a data-asset="a_${id.value}">英文原件</a></p>
          <details data-pdf-translation="${id.value}"><section data-pdf-page="1">$translation</section>
          <section data-pdf-page="2">$translation</section></details></section>"""
        assertTrue(paperMatches(paper))
        assertFalse(paperMatches(paper.replace("page=\"2\"", "page=\"3\"")))
        assertFalse(paperMatches(paper.replace("译文", "")))
        assertFalse(paperMatches(paper.replace("[0,0,0.5,0.5]", "[]")))

        for ((event, accepted) in listOf(
            "CEK06" to slideMatches(slideHtml("SL03").getString("html")),
            "CEK07" to paperMatches(paper),
            "CEK08" to paperMatches(paper.replace("page=\"2\"", "page=\"3\"")),
            "CEK09" to slideMatches(slideHtml("SL01").getString("html"))
        )) evidence.put(JSONObject().put("event", event).put("accepted", accepted))
        File("build/card-delivery.json").writeText(evidence.toString())
    }
}
