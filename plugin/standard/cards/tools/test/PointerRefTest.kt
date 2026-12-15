package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.format.CardComponents
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PointerRefTest {
    @get:Rule val temp = TemporaryFolder()

    private fun cards(): CardRepository {
        val directory = temp.newFolder()
        return CardRepository(PersonalStore(JdbcLedger(File(directory, "personal.sqlite3"))), directory)
    }

    @Test fun sameVersionReusesTheBlockDirectoryAndARealEditRebuildsIt() {
        val cards = cards()
        val source = StringBuilder("<!doctype html><html><head></head><body>")
        repeat(20) { source.append("<p>Section ").append(it).append("</p>") }
        source.append("<table><thead><tr><th>项目</th>")
        for (c in 1..7) source.append("<th>列").append(c).append("</th>")
        source.append("</tr></thead><tbody>")
        for (r in 1..10) {
            source.append("<tr><th>组").append(r).append("</th>")
            for (c in 1..7) source.append("<td>").append(r * 100 + c).append("</td>")
            source.append("</tr>")
        }
        source.append("</tbody></table></body></html>")
        val html = source.toString()
        val id = cards.create("表格/基准", html, "测试").value
        val block = 21
        val expected = CardComponents.apply(JSONObject().put("source", CardDocument.from(html)).put("cardId", id))
            .getJSONArray("blocks").getJSONObject(block - 1).getString("ref")
        val first = cards.pointerRef(id, block)
        assertEquals(expected, first)
        val cached = pointerDirectoryOf(cards)
        assertTrue(cached != null)
        val last = cards.pointerRef(id, block)
        assertEquals(first, last)
        assertTrue(pointerDirectoryOf(cards) === cached)

        val edited = html.replace("Section 0", "Updated 0")
        assertTrue(cards.save(id, edited))
        val next = cards.pointerRef(id, block)
        assertNotNull(next)
        assertNotEquals(first, next)
        assertTrue(pointerDirectoryOf(cards) !== cached)
        assertTrue(next!!.endsWith(".$block"))
    }

    private fun pointerDirectoryOf(cards: CardRepository): Any? {
        val field = CardRepository::class.java.getDeclaredField("pointerDirectory")
        field.isAccessible = true
        return field.get(cards)
    }

    @Test fun identicalParagraphsGetDistinctBlockRefsAndTheRefEditsOnlyItsOwnBlock() {
        val cards = cards()
        val document = "<!doctype html><html><head></head><body>" +
            "<p>同一段重复的话。</p><p>同一段重复的话。</p></body></html>"
        val id = cards.create("重复段", document, "测试").value
        val first = cards.pointerRef(id, 1)
        val second = cards.pointerRef(id, 2)
        assertNotNull(first)
        assertNotNull(second)
        assertNotEquals(first, second)
        assertTrue(first!!.endsWith(".1"))
        assertTrue(second!!.endsWith(".2"))

        val source = cards.read(id)!!
        val edited = CardComponents.apply(JSONObject().put("source", source).put("cardId", id)
            .put("change", JSONObject().put("ref", second).put("text", "压缩后的一句。"))).getString("source")
        assertEquals(1, Regex("<p>同一段重复的话。</p>").findAll(edited).count())
        assertEquals(1, Regex("<p>压缩后的一句。</p>").findAll(edited).count())
    }

    @Test fun anOldRefIsRejectedAfterAnotherBlockChangesAndANewRefResolves() {
        val cards = cards()
        val document = "<!doctype html><html><head></head><body>" +
            "<p>第一段</p><p>第二段</p><p>第三段</p></body></html>"
        val id = cards.create("三段", document, "测试").value
        val old = cards.pointerRef(id, 2)!!
        val current = CardComponents.apply(JSONObject().put("source", cards.read(id)!!).put("cardId", id)
            .put("change", JSONObject().put("ref", cards.pointerRef(id, 3)!!).put("text", "第三段被别处改过"))).getString("source")
        cards.save(id, current)
        val failure = runCatching {
            CardComponents.apply(JSONObject().put("source", cards.read(id)!!).put("cardId", id)
                .put("change", JSONObject().put("ref", old).put("text", "第二段压缩后")))
        }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("stale_ref"))
        assertNull(cards.pointerRef(id, 4))
    }
}
