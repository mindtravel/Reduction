package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AttachmentDeleteTest {
    @Test
    fun deletingAnAttachmentRemovesItsReferencesAndKeepsTheOriginalReadable() {
        val directory = Files.createTempDirectory("card-attachment-delete-").toFile()
        try {
            val cards = CardRepository(PersonalStore(JdbcLedger(File(directory, "personal.sqlite3"))), directory)
            cards.create("测试", "<!doctype html><html><body><p>保留</p></body></html>")
            val original = "image bytes".toByteArray()
            val ref = cards.attach("测试", "photo.png", "image/png", original.inputStream())
            cards.save("测试", "<!doctype html><html><body><p>保留</p><figure><img data-attachment=\"media:${ref.id.value}\"><figcaption>照片</figcaption></figure></body></html>")

            val removed = cards.deleteAttachment("测试", ref.id.value, cards.lifecycleRevision("测试"), "test-delete")

            assertEquals(ref.id.value, removed.getString("id"))
            assertTrue(cards.listAttachments("测试").isEmpty())
            val body = cards.read("测试").orEmpty()
            assertFalse(body.contains("media:${ref.id.value}"))
            assertFalse(body.contains("照片"))
            assertTrue(body.contains("保留"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun deletingOnePdfVersionKeepsOtherVersionsAndNotes() {
        val directory = Files.createTempDirectory("card-attachment-delete-").toFile()
        try {
            val cards = CardRepository(PersonalStore(JdbcLedger(File(directory, "personal.sqlite3"))), directory)
            cards.create("测试", "<!doctype html><html><body></body></html>")
            val source = cards.attach("测试", "source.pdf", "application/pdf", "source".toByteArray().inputStream())
            val translation = cards.attach("测试", "translation.pdf", "application/pdf", "translation".toByteArray().inputStream())
            cards.save("测试", """<!doctype html><html><body><section data-pdf-group="g">
                <p data-pdf-version="原文"><a data-attachment="media:${source.id.value}">原文</a></p>
                <p data-pdf-version="译文"><a data-attachment="media:${translation.id.value}">译文</a></p>
                <blockquote data-pdf-note="n"><p>批注 <a data-attachment="media:${translation.id.value}">译文</a></p></blockquote>
                </section></body></html>""")

            cards.deleteAttachment("测试", translation.id.value, cards.lifecycleRevision("测试"), "test-delete")

            val body = cards.read("测试").orEmpty()
            assertTrue(body.contains("media:${source.id.value}"))
            assertTrue(body.contains("原文"))
            assertTrue(body.contains("批注"))
            assertFalse(body.contains("media:${translation.id.value}"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun deletingTheOnlyPdfVersionKeepsItsNotes() {
        val directory = Files.createTempDirectory("card-attachment-delete-").toFile()
        try {
            val cards = CardRepository(PersonalStore(JdbcLedger(File(directory, "personal.sqlite3"))), directory)
            cards.create("测试", "<!doctype html><html><body></body></html>")
            val translation = cards.attach("测试", "translation.pdf", "application/pdf", "translation".toByteArray().inputStream())
            cards.save("测试", """<!doctype html><html><body><section data-pdf-group="g">
                <p data-pdf-version="译文"><a data-attachment="media:${translation.id.value}">译文</a></p>
                <blockquote data-pdf-note="n"><p>用户批注</p></blockquote>
                </section></body></html>""")

            cards.deleteAttachment("测试", translation.id.value, cards.lifecycleRevision("测试"), "test-delete")

            val body = cards.read("测试").orEmpty()
            assertFalse(body.contains("media:${translation.id.value}"))
            assertTrue(body.contains("用户批注"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun deletingOneImageKeepsAnotherImageInTheSameFigure() {
        val directory = Files.createTempDirectory("card-attachment-delete-").toFile()
        try {
            val cards = CardRepository(PersonalStore(JdbcLedger(File(directory, "personal.sqlite3"))), directory)
            cards.create("测试", "<!doctype html><html><body></body></html>")
            val first = cards.attach("测试", "first.png", "image/png", "first".toByteArray().inputStream())
            val second = cards.attach("测试", "second.png", "image/png", "second".toByteArray().inputStream())
            cards.save("测试", """<!doctype html><html><body><figure>
                <img data-attachment="media:${first.id.value}">
                <img data-attachment="media:${second.id.value}">
                <figcaption>两张图</figcaption></figure></body></html>""")

            cards.deleteAttachment("测试", first.id.value, cards.lifecycleRevision("测试"), "test-delete")

            val body = cards.read("测试").orEmpty()
            assertFalse(body.contains("media:${first.id.value}"))
            assertTrue(body.contains("media:${second.id.value}"))
            assertTrue(body.contains("两张图"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun unknownAttachmentIsRejectedWithoutChangingTheCard() {
        val directory = Files.createTempDirectory("card-attachment-delete-").toFile()
        try {
            val cards = CardRepository(PersonalStore(JdbcLedger(File(directory, "personal.sqlite3"))), directory)
            cards.create("测试", "<!doctype html><html><body><p>正文</p></body></html>")
            val before = cards.read("测试")
            val failure = runCatching { cards.deleteAttachment("测试", "missing.png", cards.lifecycleRevision("测试"), "test-missing") }
            assertTrue(failure.isFailure)
            assertEquals(before, cards.read("测试"))
        } finally {
            directory.deleteRecursively()
        }
    }
}
