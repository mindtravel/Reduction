package com.mindtravel.reduction.checks.application.feature.article

import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy

import com.mindtravel.reduction.plugin.standard.cards.format.CardArchive
import com.mindtravel.reduction.plugin.standard.cards.format.CardComponentBridge
import com.mindtravel.reduction.plugin.standard.cards.privacy.attachmentsForExport
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class DerivedAttachmentPrivacyTest {
    private val hidden = "11111111111111111111111111111111"
    private val visible = "22222222222222222222222222222222"
    private val policy = PublicCardPrivacy.builtIn({ asset ->
        requireNotNull(javaClass.classLoader.getResourceAsStream(asset)).bufferedReader().use { it.readText() }
    })

    private fun component(id: String, name: String, content: String): String {
        val file = JSONObject().put("id", id).put("name", name).put("type", "text/plain").put("text", content)
        return JSONObject(CardComponentBridge.prepare(JSONObject().put("attachment", file).toString())).getString("html")
    }

    @Test fun redactingAnExcerptExcludesItsOriginalAcrossTheEntirePublicPackage() {
        val privateBytes = "Public line\nRestricted line".toByteArray()
        val publicBytes = "Visible attachment".toByteArray()
        val first = component(hidden, "memo.txt", privateBytes.decodeToString()).replace("Restricted line", "<card-private>Restricted line</card-private>")
        val second = component(visible, "readme.txt", publicBytes.decodeToString())
        val duplicate = component(hidden, "memo.txt", privateBytes.decodeToString())
        val reused = """<p><a href="/card-media/file/$hidden">memo.txt</a></p><code>media:$hidden</code>"""
        val source = "<!doctype html><html><body>$first$second$duplicate$reused</body></html>"
        val projected = policy.project(source)
        assertEquals(listOf("Public line", "Visible attachment"), Jsoup.parse(projected).select("figure p").map { it.text() })
        assertTrue(projected.contains("readme.txt"))
        for (denied in listOf("memo.txt", "Restricted line")) assertFalse(projected.contains(denied))
        assertEquals("media:$hidden", Jsoup.parse(projected).selectFirst("code")!!.wholeText())
        val files = listOf(AttachmentRef(AttachmentId(hidden), "memo.txt", "text/plain", BlobHash.of(privateBytes)),
            AttachmentRef(AttachmentId(visible), "readme.txt", "text/plain", BlobHash.of(publicBytes)))
        val allowed = files.attachmentsForExport(projected, projected != source)
        assertEquals(listOf(visible), allowed.map { it.id.value })
        val bytes = ByteArrayOutputStream()
        val pdf = "%PDF-1.4\nPUBLIC_DOCUMENT\n%%EOF\n".toByteArray()
        CardArchive.writePdf(pdf.inputStream(), allowed.map {
            CardArchive.Attachment(it.id.value, it.filename, it.mediaType, it.content.value) { publicBytes.inputStream() }
        }, bytes)
        val archive = mutableMapOf<String, ByteArray>()
        ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                archive[entry.name] = zip.readBytes()
            }
        }
        assertEquals(setOf("card.pdf", "manifest.json", "attachments/$visible/readme.txt"), archive.keys)
        assertFalse("card.html" in archive)
        assertArrayEquals(pdf, archive.getValue("card.pdf"))
        assertArrayEquals(publicBytes, archive.getValue("attachments/$visible/readme.txt"))
        val manifest = archive.getValue("manifest.json").decodeToString()
        assertFalse(manifest.contains(hidden) || manifest.contains("memo.txt"))
        assertTrue(manifest.contains(BlobHash.of(publicBytes).value))
    }

    @Test fun unmodifiedComponentsKeepTheirOriginalsWhenAnotherParagraphIsRedacted() {
        val files = component(hidden, "main.cpp", "int value = 42;") + component(visible, "readme.txt", "unchanged")
        val beginning = "<!doctype html><html><body>$files"
        val end = "</body></html>"
        assertEquals(beginning + end, policy.project(beginning + end))
        assertEquals(beginning + "<p></p>" + end, policy.project(beginning + "<p><card-private>outside</card-private></p>" + end))
        val source = beginning.replace("int value", "<card-private>int</card-private> value") + end
        val public = policy.project(source)
        val parsed = Jsoup.parse(public)
        assertEquals(" value = 42;", parsed.selectFirst("pre")!!.wholeText())
        assertEquals("", parsed.selectFirst("pre")!!.attr("data-card-source"))
        assertFalse(public.contains("main.cpp") || public.contains(hidden))
        assertTrue(public.contains(visible))
    }
}
