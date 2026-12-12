package com.mindtravel.reduction.checks.application.feature.chat.model.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CardAttachmentsTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private val cards by lazy { com.mindtravel.reduction.checks.application.feature.chat.data.testCards(temporary.newFolder()) }

    private fun pdf(pages: Int): String {
        val id = cards.saveMedia("%PDF-1.4".toByteArray(), "pdf")!!
        for (page in 1..pages) assertTrue(cards.savePage(id, page, byteArrayOf(page.toByte(), 2, 3)))
        return id
    }

    @Test
    fun aPdfIsKeptWithItsPagesAndTheyGoWhenItDoes() {
        val id = pdf(3)
        assertEquals(listOf("$id.p1.jpg", "$id.p2.jpg", "$id.p3.jpg"), cards.pages(id).map { it.name })
        assertEquals(cards.pages(id)[1], cards.pageFile("$id.p2.jpg"))
        // A page is only kept for a PDF that is there, and only under a name that is a page's.
        assertFalse(cards.savePage("m000000000000.pdf", 1, byteArrayOf(1)))
        assertFalse(cards.savePage(id, 0, byteArrayOf(1)))
        assertEquals(null, cards.pageFile("../$id.p1.jpg"))
        cards.save("报告", "![季报](media:$id)")
        assertEquals(listOf(id),cards.listAttachments("报告").map { it.filename })
        assertEquals(3,cards.pages(id).size)
    }

    @Test
    fun aPictureIsPutIntoACardByTheIdTheProgramGaveItAndAMadeUpIdIsRefused() {
        val picture = cards.saveMedia(byteArrayOf(7, 7), "jpg")!!
        cards.save("稿子", "第一段\n\n第二段\n\n配图说明：助手先搜昨天\n\n第三段")
        val source = cards.document("稿子")!!
        fun append(id: String) = cards.save("稿子", source.replace("</body>",
            "<figure><img data-attachment=\"media:$id\"><figcaption>截图</figcaption></figure></body>"))
        assertTrue(runCatching { append("m00000000dead.png") }.isFailure)
        assertFalse(cards.read("稿子")!!.contains("media:"))
        assertTrue(append(picture))
        val doc = org.jsoup.Jsoup.parse(cards.read("稿子")!!)
        assertEquals("media:$picture",doc.selectFirst("figure img")!!.attr("data-attachment"))
        assertEquals("第一段", doc.selectFirst("p")!!.text())
        assertEquals("截图", doc.selectFirst("figcaption")!!.text())
    }
}
