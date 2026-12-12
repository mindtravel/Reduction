package com.mindtravel.reduction.plugin.standard.cards.format

import org.json.JSONArray
import org.jsoup.Jsoup
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

class CardArchiveTest {
    private val pdf = "%PDF-1.4\nCARD document\n%%EOF\n".toByteArray()
    private val id = "a".repeat(32)

    @Test fun independentCardsKeepArbitraryOriginalsAndTheirManifest() {
        val fixtures = CardAttachmentFixtures.knownAndMalformed() + CardAttachmentFixtures.arbitraryOriginals()
        val selectors = mapOf(
            "text" to "figure > p", "source" to "pre[data-card-source] > code", "markdown" to "figure > h1",
            "image" to "figure > img", "audio" to "figure > audio[controls]", "video" to "figure > video[controls]",
            "pdf" to "section[data-pdf-group] p[data-pdf-version] > a", "file" to "p > a"
        )
        for ((index, file) in fixtures.withIndex()) {
            val id = CardAttachmentFixtures.idFor(index)
            val source = file.toCard(id)
            val body = Jsoup.parse(source).body()
            assertEquals(file.name, 1, body.childrenSize())
            assertEquals(file.name, 1, body.select(selectors.getValue(file.kind)).size)
            assertEquals(file.name, setOf(CardAssetIds.forStore(id)), body.select("[data-asset]").eachAttr("data-asset").toSet())
            val shownName = body.selectFirst("[data-card-source]")?.attr("data-card-source") ?: body.text()
            assertTrue(file.name, file.name in shownName)

            val digest = file.sha256
            val original = CardArchive.Attachment(id, file.name, file.mime, digest) { file.bytes.inputStream() }
            val out = ByteArrayOutputStream()
            CardArchive.writePdf(pdf.inputStream(), listOf(original), out)
            val entries = entries(out)
            val manifest = JSONArray(entries.getValue("manifest.json").decodeToString())
            assertEquals(file.name, 1, manifest.length())
            val receipt = manifest.getJSONObject(0)
            assertEquals(file.name, id, receipt.getString("id"))
            assertEquals(file.name, receipt.getString("name"))
            assertEquals(file.mime, receipt.getString("type"))
            assertEquals(digest, receipt.getString("sha256"))
            assertEquals(file.bytes.size.toLong(), receipt.getLong("size"))
            val path = receipt.getString("path")
            assertTrue(path, path.startsWith("attachments/$id/") && path.split('/').size == 3)
            assertEquals(path, CardArchive.attachmentPath(original))
            assertEquals(setOf("card.pdf", "manifest.json", path), entries.keys)
            assertFalse("card.html" in entries)
            assertArrayEquals(pdf, entries.getValue("card.pdf"))
            assertArrayEquals(file.name, file.bytes, entries.getValue(path))
        }
    }

    @Test fun sameLeafNamesReceiveDistinctArchivePathsForPdfLinks() {
        val first = CardArchive.Attachment(id, "同名.pdf", "application/pdf", null) { "".byteInputStream() }
        val second = CardArchive.Attachment("b".repeat(32), "同名.pdf", "application/pdf", null) { "".byteInputStream() }
        val out = ByteArrayOutputStream()
        CardArchive.writePdf(pdf.inputStream(), listOf(first, second), out)
        val manifest = JSONArray(String(entries(out).getValue("manifest.json")))
        val paths = (0 until manifest.length()).map { manifest.getJSONObject(it).getString("path") }.toSet()
        assertEquals(2, paths.size)
        assertEquals(CardArchive.attachmentPath(first), manifest.getJSONObject(0).getString("path"))
        assertEquals(CardArchive.attachmentPath(second), manifest.getJSONObject(1).getString("path"))
    }

    @Test fun archivesUseTheSamePortableEntryPathAndKeepTheOriginalName() {
        val attachment = CardArchive.Attachment(id, "CON.txt", "text/plain",
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855") { "".byteInputStream() }
        val out = ByteArrayOutputStream()
        CardArchive.writeMarkdown("正文".byteInputStream(), listOf(attachment), out)
        val entries = entries(out)
        val path = CardArchive.markdownAssetPath(attachment)
        val receipt = JSONArray(String(entries.getValue("manifest.json"))).getJSONObject(0)
        assertEquals("assets/$id/_CON.txt", path)
        assertEquals(path, receipt.getString("path"))
        assertEquals("CON.txt", receipt.getString("name"))
        assertEquals("text/plain", receipt.getString("type"))
        assertEquals(0L, receipt.getLong("size"))
        assertEquals(attachment.expectedSha256, receipt.getString("sha256"))
        assertEquals(0, entries.getValue(path).size)
        assertEquals("正文", String(entries.getValue("card.md")))
    }

    @Test fun aCorruptOrMissingOriginalHasNoManifest() {
        for (open in listOf<() -> InputStream>({ "wrong bytes".byteInputStream() }, { throw IOException("missing") })) {
            val out = ByteArrayOutputStream()
            val attachment = CardArchive.Attachment(id, "损坏.txt", "text/plain", "0".repeat(64), open)
            val error = runCatching { CardArchive.writePdf(pdf.inputStream(), listOf(attachment), out) }.exceptionOrNull()
            assertEquals("附件缺失或校验失败：损坏.txt", error?.message)
            assertFalse("manifest.json" in entries(out))
        }
    }

    @Test fun anOlderIdKeepsItsIdentityWithoutAffectingTheArchiveDirectory() {
        val oldId = "../old:reference"
        val attachment = CardArchive.Attachment(oldId, "旧附件.txt", "text/plain", null) { "原件".byteInputStream() }
        val out = ByteArrayOutputStream()
        CardArchive.writePdf(pdf.inputStream(), listOf(attachment), out)
        val entries = entries(out)
        val receipt = JSONArray(String(entries.getValue("manifest.json"))).getJSONObject(0)
        val path = receipt.getString("path")
        assertEquals(oldId, receipt.getString("id"))
        assertTrue(Regex("""attachments/id-[0-9a-f]{64}/旧附件\.txt""").matches(path))
        assertEquals("原件", String(entries.getValue(path)))
        assertArrayEquals(pdf, entries.getValue("card.pdf"))
        assertFalse("card.html" in entries)
    }

    private fun entries(output: ByteArrayOutputStream): Map<String, ByteArray> =
        ZipInputStream(output.toByteArray().inputStream()).use { archive ->
            buildMap {
                while (true) {
                    val entry = archive.nextEntry ?: break
                    put(entry.name, archive.readBytes())
                }
            }
        }
}
