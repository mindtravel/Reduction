package com.mindtravel.reduction.checks.application.feature.article

import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy

import com.mindtravel.reduction.plugin.standard.cards.format.CardArchive
import com.mindtravel.reduction.plugin.standard.cards.format.CardComponentBridge
import com.mindtravel.reduction.plugin.standard.cards.privacy.publicExportSnapshot
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.checks.application.feature.chat.data.testCards
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class CardResourceProjectionTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun policy() = PublicCardPrivacy.builtIn({ path ->
        requireNotNull(javaClass.classLoader.getResourceAsStream(path)).bufferedReader().use { it.readText() }
    })
    private fun archive(cards: CardRepository, id: String): Map<String, ByteArray> {
        val snapshot = cards.publicExportSnapshot(id, policy()::project)
        val bytes = ByteArrayOutputStream()
        CardArchive.writeCard(snapshot.body, snapshot.archiveAttachments(cards::openOriginal), bytes)
        snapshot.requireCurrent()
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; entries[entry.name] = zip.readBytes() }
        }
        return entries
    }

    @Test fun browserEquivalentPrivateUrlsBlockSameContentAliasesInTheActualArchive() {
        val cards = testCards(temporary.newFolder())
        val id = cards.create("规范地址", "<p>seed</p>").value
        val bytes = "PRIVATE_ORIGINAL_BYTES".toByteArray()
        val hidden = cards.attach(id, "private.txt", "text/plain", bytes.inputStream())
        val alias = cards.attach(id, "alias.txt", "text/plain", bytes.inputStream())
        val visible = cards.attach(id, "public.txt", "text/plain", "PUBLIC".byteInputStream())
        val variants = listOf(
            " /card-media/file/${hidden.id.value} ",
            "HtTp://LOCALHOST/card-media/file/${hidden.id.value}",
            "ht\ttp://loca\nlhost/card-me\rdia/file/${hidden.id.value}",
            "/card-media/file/" + hidden.id.value.map { "%%%02x".format(it.code) }.joinToString("")
        )
        for (address in variants) {
            val source = """<!doctype html><html><body><card-private><a href="$address">hidden</a></card-private>
                <a href="media:${alias.id.value}">alias</a><a href="media:${visible.id.value}">PUBLIC LINK</a>
                <pre><code>media:${hidden.id.value}</code></pre></body></html>"""
            assertTrue(cards.save(id, source))
            val entries = archive(cards, id)
            assertEquals(setOf("card.html", "manifest.json", "attachments/${visible.id.value}/public.txt"), entries.keys)
            assertArrayEquals("PUBLIC".toByteArray(), entries.getValue("attachments/${visible.id.value}/public.txt"))
            val doc = Jsoup.parse(entries.getValue("card.html").decodeToString())
            assertEquals(listOf("PUBLIC LINK"), doc.select("a").map { it.text() })
            assertEquals("media:${hidden.id.value}", doc.selectFirst("code")!!.wholeText())
            assertFalse(entries.values.any { it.decodeToString().contains("PRIVATE_ORIGINAL_BYTES") })
            assertEquals(source, cards.read(id))
        }
    }

    @Test fun encodedPublicOriginalSurvivesUnrelatedPrivacyRedactionInTheActualArchive() {
        val cards = testCards(temporary.newFolder())
        val id = cards.create("Public original address", "<p>seed</p>").value
        val bytes = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAFklEQVR4nGMUibrDwMDAxMDAwMDAAAAO2gFO12e/OwAAAABJRU5ErkJggg==")
        val visible = cards.attach(id, "public.png", "image/png", bytes.inputStream())
        val variants = listOf(
            "/%63ard-media/%66ile/${visible.id.value}",
            "/card-me\tdia/fi\nle/${visible.id.value}"
        )
        for (address in variants) {
            val source = "<!doctype html><html><body><p>PUBLIC</p><card-private><p>PRIVATE_NOTE</p></card-private><img src=\"$address\"></body></html>"
            assertTrue(cards.save(id, source))
            val snapshot = cards.publicExportSnapshot(id, policy()::project)
            assertEquals("PR05 must preserve the unrelated public original: $address", listOf(visible.id), snapshot.attachments.map { it.id })
            assertArrayEquals(bytes, snapshot.readVisibleMedia("file/${visible.id.value}") { path ->
                assertEquals("file/${visible.id.value}", path)
                cards.openOriginal(visible.id).use { it.readBytes() }
            })
            val entries = archive(cards, id)
            assertEquals(setOf("card.html", "manifest.json", "attachments/${visible.id.value}/public.png"), entries.keys)
            assertArrayEquals(bytes, entries.getValue("attachments/${visible.id.value}/public.png"))
            val public = entries.getValue("card.html").decodeToString()
            assertFalse(public.contains("PRIVATE_NOTE"))
            assertEquals(address, Jsoup.parse(public).selectFirst("img")!!.attr("src"))
            assertEquals(source, cards.read(id))
            assertArrayEquals(bytes, cards.openOriginal(visible.id).use { it.readBytes() })
        }
    }

    @Test fun importedMarkdownImageCannotSurviveInAnUnredactedDerivedDuplicate() {
        val cards = testCards(temporary.newFolder())
        val id = cards.create("派生图像", "<p>seed</p>").value
        val dataImage = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAFklEQVR4nGMUibrDwMDAxMDAwMDAAAAO2gFO12e/OwAAAABJRU5ErkJggg=="
        val markdown = "Public summary\n\n![PRIVATE_IMAGE]($dataImage)\n\nPublic ending"
        val ref = cards.attach(id, "report.md", "text/markdown", markdown.byteInputStream())
        val input = JSONObject().put("id", ref.id.value).put("name", ref.filename).put("type", ref.mediaType).put("text", markdown)
        val imported = JSONObject(CardComponentBridge.prepare(JSONObject().put("attachment", input).toString())).getString("html")
        val marked = Jsoup.parseBodyFragment(imported).apply { outputSettings().prettyPrint(false) }
        val image = requireNotNull(marked.selectFirst("img"))
        assertEquals(dataImage, image.attr("src"))
        val wrapper = Element("card-private")
        image.before(wrapper)
        wrapper.appendChild(image)
        val safeExcerpt = """<figure data-card-derived-from="${ref.id.value}"><p>Public summary</p></figure>"""
        val source = "<!doctype html><html><body>${marked.body().html()}$imported$safeExcerpt<pre>data-card-privacy media:${ref.id.value}</pre></body></html>"
        assertTrue(cards.save(id, source))
        val entries = archive(cards, id)
        assertEquals(setOf("card.html", "manifest.json"), entries.keys)
        val public = entries.getValue("card.html").decodeToString()
        val doc = Jsoup.parse(public)
        assertEquals(listOf("Public summary", "Public ending", "Public summary"), doc.select("figure p").map { it.text() }.filter(String::isNotBlank))
        assertEquals(2, doc.select("figure").size)
        assertFalse(public.contains(dataImage) || public.contains("PRIVATE_IMAGE"))
        assertEquals("data-card-privacy media:${ref.id.value}", doc.selectFirst("pre")!!.wholeText())
        assertEquals(source, cards.read(id))
        assertEquals(markdown, cards.openOriginal(ref.id).bufferedReader().use { it.readText() })
    }
}
