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

            val removed = cards.deleteAttachment("测试", "photo.png")

            assertEquals(ref.id, removed.id)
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
    fun unknownAttachmentIsRejectedWithoutChangingTheCard() {
        val directory = Files.createTempDirectory("card-attachment-delete-").toFile()
        try {
            val cards = CardRepository(PersonalStore(JdbcLedger(File(directory, "personal.sqlite3"))), directory)
            cards.create("测试", "<!doctype html><html><body><p>正文</p></body></html>")
            val before = cards.read("测试")
            val failure = runCatching { cards.deleteAttachment("测试", "missing.png") }
            assertTrue(failure.isFailure)
            assertEquals(before, cards.read("测试"))
        } finally {
            directory.deleteRecursively()
        }
    }
}
