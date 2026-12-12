package com.mindtravel.reduction.checks.application.feature.article

import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy

import com.mindtravel.reduction.plugin.standard.cards.format.CardArchive
import com.mindtravel.reduction.plugin.standard.cards.privacy.attachmentsForExport
import com.mindtravel.reduction.plugin.standard.cards.privacy.publicExportSnapshot
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class PublicCardPrivacyContainerTest {
    private fun copySelection(source: String, part: String, format: String = "html"): JSONObject {
        val start = source.indexOf(part)
        require(start >= 0)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(source.toByteArray()).joinToString("") { "%02x".format(it) }
        return JSONObject().put("format",format).put("start",start).put("end",start+part.length).put("sourceSha256",digest)
    }
    @get:Rule val temporary = TemporaryFolder()
    private fun policy(selected: () -> String? = { null }) = PublicCardPrivacy.builtIn({ asset ->
        requireNotNull(javaClass.classLoader.getResourceAsStream(asset)).bufferedReader().use { it.readText() }
    }, selected)

    @Test fun publicProjectionAndClipboardRemoveEveryKindOfPrivateComponent() {
        val fragments = listOf(
            "<p>PRIVATE_PARAGRAPH</p>",
            "<table><tbody><tr><td>PRIVATE_TABLE</td></tr></tbody></table>",
            "<figure><img alt=\"PRIVATE_IMAGE\" src=\"media:11111111111111111111111111111111\"></figure>",
            "<audio controls src=\"media:22222222222222222222222222222222\">PRIVATE_AUDIO</audio>",
            "<video controls src=\"media:33333333333333333333333333333333\">PRIVATE_VIDEO</video>",
            "<pre><code>PRIVATE_SOURCE\nline two</code></pre>",
            "<section data-pdf-group=\"g\"><p>PRIVATE_PDF</p></section>",
            "<ol><li>PRIVATE_LIST</li></ol>",
            "<figure><svg><text>PRIVATE_SVG</text></svg></figure>"
        )
        for (fragment in fragments) {
            val source = "<!doctype html><html><body><p>PUBLIC_BEFORE</p><card-private>\n$fragment\n<card-private>PRIVATE_NESTED</card-private></card-private><p>PUBLIC_AFTER</p></body></html>"
            val expected = "<!doctype html><html><body><p>PUBLIC_BEFORE</p><p>PUBLIC_AFTER</p></body></html>"
            val privacy = policy()
            assertEquals(fragment, expected, privacy.project(source))
            assertEquals(expected, privacy.project(privacy.project(source)))
            val request = JSONObject().put("card", "fixture").put("kind", "whole").put("source", source)
            var grants = 0
            val copy = JSONObject(privacy.clipboard(request.toString()) { grants++ })
            assertFalse(copy.toString(), copy.has("error"))
            assertFalse(copy.getString("text").contains("PRIVATE_"))
            assertTrue(copy.getString("text").contains("PUBLIC_BEFORE"))
            assertTrue(copy.getString("text").contains("PUBLIC_AFTER"))
            assertEquals(2, grants)
            assertThrows(IllegalArgumentException::class.java) { policy { "block-private" }.project(source) }
        }
    }

    @Test fun visibleCodeIsPreservedInHtmlAndMarkdownIncludingEscapedTagExamples() {
        val html = "<!doctype html><html><body><pre><code>data-card-privacy\n&lt;card-private&gt;EXAMPLE&lt;/card-private&gt;</code></pre></body></html>"
        val markdown = "# Example\n\n```html\n<card-private>EXAMPLE</card-private>\n```\n\n`data-card-privacy` and `$" + "x+y$`\n"
        for (source in listOf(html, markdown)) {
            assertEquals(source, policy().project(source))
            assertEquals(source, policy { "block-private" }.project(source))
        }
        val fragment = "<pre><code>data-card-privacy</code></pre>"
        val request = JSONObject().put("card", "fixture").put("kind", "source").put("source", fragment).put("selection", copySelection(fragment,fragment))
        assertEquals("data-card-privacy", JSONObject(policy().clipboard(request.toString()) {}).getString("text"))
    }

    @Test fun aHiddenOriginalCannotReturnThroughAnotherBlockLinkOrUnreferencedZipEntry() {
        val hidden = "11111111111111111111111111111111"
        val visible = "22222222222222222222222222222222"
        val privateBytes = "PRIVATE_ORIGINAL_BYTES".toByteArray()
        val publicBytes = "PUBLIC_ORIGINAL_BYTES".toByteArray()
        val source = """<!doctype html><html><body>
            <card-private><figure><img data-attachment="media:$hidden" alt="PRIVATE_IMAGE"></figure></card-private>
            <figure><img data-attachment="media:$hidden" alt="DUPLICATE_PRIVATE_IMAGE"></figure>
            <p><a href="/card-media/file/$hidden">PRIVATE_DOWNLOAD</a></p>
            <p><a href="/card-media/file/${"%31".repeat(32)}">PRIVATE_ENCODED_DOWNLOAD</a></p>
            <p><a href="media:$visible">PUBLIC_DOWNLOAD</a></p>
            </body></html>"""
        val public = policy().project(source)
        assertFalse(public, public.contains(hidden))
        assertFalse(public, public.contains("PRIVATE_"))
        assertTrue(public.contains(visible))
        assertTrue(Jsoup.parse(public).select("card-private,[data-card-privacy]").isEmpty())
        val refs = listOf(
            AttachmentRef(AttachmentId(hidden), "private.txt", "text/plain", BlobHash.of(privateBytes)),
            AttachmentRef(AttachmentId(visible), "public.txt", "text/plain", BlobHash.of(publicBytes))
        )
        val allowed = refs.attachmentsForExport(public, public != source)
        assertEquals(listOf(visible), allowed.map { it.id.value })
        val output = ByteArrayOutputStream()
        val pdf = "%PDF-1.4\nPUBLIC_DOCUMENT\n%%EOF\n".toByteArray()
        CardArchive.writePdf(pdf.inputStream(), allowed.map {
            CardArchive.Attachment(it.id.value, it.filename, it.mediaType, it.content.value) { publicBytes.inputStream() }
        }, output)
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; entries[entry.name] = zip.readBytes() }
        }
        assertEquals(setOf("card.pdf", "manifest.json", "attachments/$visible/public.txt"), entries.keys)
        assertFalse("card.html" in entries)
        assertArrayEquals(pdf, entries.getValue("card.pdf"))
        assertArrayEquals(publicBytes, entries.getValue("attachments/$visible/public.txt"))
        assertFalse(entries.values.any { it.decodeToString().contains("PRIVATE_") || it.decodeToString().contains(hidden) })
        assertTrue(source.contains("PRIVATE_IMAGE"))
    }

    @Test fun unredactedCodeDoesNotChangeAttachmentEligibilityAndMalformedContainersRefuseCopy() {
        val source = "<!doctype html><html><body><pre>data-card-privacy</pre></body></html>"
        val id = "33333333333333333333333333333333"
        val refs = listOf(AttachmentRef(AttachmentId(id), "unreferenced.txt", "text/plain", BlobHash.of("public".toByteArray())))
        val public = policy().project(source)
        assertEquals(source, public)
        assertEquals(refs, refs.attachmentsForExport(public, public != source))
        for (broken in listOf("<card-private><p>PRIVATE_UNCLOSED</p>", "<table><card-private><tr><td>PRIVATE_MOVED</td></tr></card-private></table>")) {
            val request = JSONObject().put("card", "fixture").put("kind", "whole").put("source", broken)
            val result = JSONObject(policy().clipboard(request.toString()) {})
            assertTrue(result.toString(), result.has("error"))
            assertFalse(result.has("text"))
        }
    }

    @Test fun markdownPrivateOriginalsCannotEscapeThroughPublicImageReferences() {
        val id = "44444444444444444444444444444444"
        val privateImage = "<card-private>\n\n![secret](media:$id)\n\n</card-private>"
        assertEquals("\n\nPUBLIC", policy().project(privateImage + "\n\nPUBLIC"))
        assertThrows(IllegalArgumentException::class.java) {
            policy().project(privateImage + "\n\n![duplicate](media:$id)")
        }
    }

    @Test fun detachedClipboardFragmentsCannotLoseTheirPrivateAncestors() {
        val source = "<!doctype html><html><body><card-private><p>PRIVATE_ONLY</p><table><tr><td>PRIVATE_CELL</td></tr></table></card-private><p>PUBLIC_ONLY</p></body></html>"
        for (fragment in listOf("<p>PRIVATE_ONLY</p>", "<table><tr><td>PRIVATE_CELL</td></tr></table>", "<p>INVENTED</p>")) {
            val request = JSONObject().put("card", "fixture").put("kind", "block").put("source", source)
            if (source.contains(fragment)) request.put("selection",copySelection(source,fragment)) else request.put("fragment",fragment)
            val result = JSONObject(policy().clipboard(request.toString()) {})
            assertTrue(result.toString(), result.has("error"))
            assertFalse(result.has("text"))
        }
        val request = JSONObject().put("card", "fixture").put("kind", "block").put("source", source)
            .put("selection", copySelection(source,"<p>PUBLIC_ONLY</p>"))
        assertEquals("PUBLIC_ONLY", JSONObject(policy().clipboard(request.toString()) {}).getString("text"))
        request.remove("selection")
        request.put("fragment","<p>PUBLIC_ONLY</p>")
        assertTrue(JSONObject(policy().clipboard(request.toString()) {}).has("error"))
    }

    @Test fun publicSnapshotExcludesOtherIdsAndDraftsWithTheSamePrivateOriginalBytes() {
        val cards = com.mindtravel.reduction.checks.application.feature.chat.data.testCards(temporary.newFolder())
        val id = cards.create("隐私别名", "<p>initial</p>").value
        val privateBytes = "PRIVATE_ORIGINAL_SAME_BYTES".toByteArray()
        val a = cards.attach(id, "private.txt", "text/plain", privateBytes.inputStream())
        val b = cards.attach(id, "different-name.txt", "text/plain", privateBytes.inputStream())
        val visible = cards.attach(id, "public.txt", "text/plain", "PUBLIC_FILE".byteInputStream())
        val staged = cards.stageAttachment("draft-copy.txt", "text/plain", privateBytes)
        assertNotEquals(a.id, b.id)
        assertEquals(a.content, b.content)
        assertEquals(a.content, requireNotNull(cards.stagedAttachment(staged)).content)
        val source = """<!doctype html><html><body><card-private><a href="media:${a.id.value}">private</a></card-private>
            <a href="media:${b.id.value}">duplicate</a><a href="media:${visible.id.value}">PUBLIC_FILE_LINK</a></body></html>"""
        assertTrue(cards.save(id, source))
        val draft = source.replace("</body>", "<a href=\"media:$staged\">draft duplicate</a></body>")
        val snapshot = cards.publicExportSnapshot(id, policy()::project, cards::pathOf, { _, _ -> draft }, { known, body ->
            val knownIds = known.map { it.id.value }.toSet()
            cards.embeddedFileIds(body).filterNot(knownIds::contains).mapNotNull(cards::stagedAttachment)
        })
        snapshot.requireCurrent()
        assertEquals(listOf(visible.id), snapshot.attachments.map { it.id })
        for (blocked in listOf(a.id.value, b.id.value, staged)) assertFalse(snapshot.body, snapshot.body.contains(blocked))
        val output = ByteArrayOutputStream()
        val pdf = "%PDF-1.4\nPUBLIC_DOCUMENT\n%%EOF\n".toByteArray()
        CardArchive.writePdf(pdf.inputStream(), snapshot.archiveAttachments(cards::openOriginal) {
            cards.originalCopy(it).inputStream()
        }, output)
        val names = mutableListOf<String>()
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                names += entry.name
                assertFalse(zip.readBytes().decodeToString().contains("PRIVATE_ORIGINAL_SAME_BYTES"))
            }
        }
        assertEquals(setOf("card.pdf", "manifest.json", "attachments/${visible.id.value}/public.txt"), names.toSet())
        assertFalse("card.html" in names)
        assertEquals(source, cards.read(id))
        assertArrayEquals(privateBytes, cards.openOriginal(a.id).use { it.readBytes() })
    }
}
