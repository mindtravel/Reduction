package com.mindtravel.reduction.plugin.standard.cards.tools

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
    @Test fun readActualOriginals() {
        val evidence = JSONArray()
        val id = AttachmentId.new()
        fun checkItem(edge: String, body: String, bytes: ByteArray, corrupted: Boolean = false) {
            val pdf = edge == "CEK05" || edge == "CEK07"
            val ref = AttachmentRef(id, if(pdf)"paper.pdf" else "deck.html",
                if(pdf)"application/pdf" else "text/html", BlobHash.of(bytes))
            val card = Card(CardId.new(),"样例",document=body,attachments=listOf(ref))
            val format = if(pdf) CardDeliveryEvidence.PAPER else CardDeliveryEvidence.SLIDES
            val actual = format.matches(card) { if(corrupted) byteArrayOf().inputStream() else bytes.inputStream() }
            assertEquals("card-delivery-check.md $edge",edge=="CEK05"||edge=="CEK06",actual)
            evidence.put(JSONObject().put("event",edge).put("accepted",actual))
        }
        val pdf = ByteArrayOutputStream().also { stream ->
            PDDocument().use { doc ->
                repeat(2) {
                    val page=PDPage()
                    doc.addPage(page)
                    PDPageContentStream(doc,page).use { it.addRect(1f,1f,20f,20f); it.fill() }
                }
                doc.save(stream)
            }
        }.toByteArray()
        val translation = """<p data-pdf-box="[0,0,0.5,0.5]" data-pdf-masks="[]" data-pdf-size="0.1">译文</p>"""
        val paper = """<section data-pdf-group="g"><p data-pdf-version><a data-asset="a_${id.value}">英文原件</a></p>
          <details data-pdf-translation="${id.value}"><section data-pdf-page="1">$translation</section>
          <section data-pdf-page="2">$translation</section></details></section>"""
        checkItem("CEK05",paper,pdf)
        checkItem("CEK07",paper,pdf,true)
        checkItem("CEK07",paper.replace("page=\"2\"","page=\"3\""),pdf)
        checkItem("CEK07",paper.replace("译文",""),pdf)
        checkItem("CEK07",paper.replace("[0,0,0.5,0.5]","[]"),pdf)
        val slides = """<section data-slides><a data-asset="a_${id.value}">演示</a></section>"""
        val source = """<script>const slides=[{"draw":"node('内容',0,0)"},{"draw":"node('结束',0,0)"}];</script>"""
        val svg = "<svg><text data-slot='0'>内容</text></svg>"
        val deck = source + """<script type="application/json" id="card-pages">{"drawings":["$svg","$svg"]}</script>"""
        checkItem("CEK06",slides,deck.toByteArray())
        checkItem("CEK08",slides,source.toByteArray())
        checkItem("CEK08",slides,deck.replace("slot='0'","slot='3'").toByteArray())
        checkItem("CEK08",slides,deck.replace(svg,"<svg/>").toByteArray())
        checkItem("CEK08",slides,deck.toByteArray(),true)
        File("build/card-delivery.json").writeText(evidence.toString())
    }
}
