package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** search_cards also finds words in the card body; name and purpose hits stay first and no body is returned. */
class CardBodySearchTest {
    private fun cards(): CardRepository {
        val directory = Files.createTempDirectory("card-body-search-").toFile()
        return CardRepository(PersonalStore(JdbcLedger(File(directory, "personal.sqlite3"))), directory)
    }

    private fun html(body: String) = "<!doctype html><html><head><style>p{color:red}</style></head><body>$body</body></html>"

    @Test fun englishWordsInTheBodyMatchWithoutMarkupAndCarryASnippet() {
        val cards = cards()
        val id = cards.create("Notes/Q3", html("<p>The quarterly <b>Revenue</b> forecast &amp; plan</p>")).value
        cards.create("Notes/Other", html("<p>nothing here</p>"))
        val hit = cards.findCards("revenue FORECAST").single()
        assertEquals(id, hit.id)
        assertTrue(hit.snippet!!.contains("Revenue forecast & plan"))
        assertFalse(hit.snippet!!.contains("<"))
        assertFalse("style text is not body text", hit.snippet!!.contains("color"))
        assertTrue(cards.findCards("color").isEmpty())
    }

    @Test fun chineseQueriesWithoutSpacesMatchTheirPartsInTheBody() {
        val cards = cards()
        val id = cards.create("记录/周会", html("<p>我们讨论了机器学习，下周开始写论文。</p>")).value
        assertEquals(listOf(id), cards.findCards("机器学习").map { it.id })
        assertEquals(listOf(id), cards.findCards("机器学习论文").map { it.id })
        assertTrue(cards.findCards("深度学习论文").isEmpty())
        assertTrue(cards.findCards("机器学习论文").single().snippet!!.contains("机器学习"))
    }

    @Test fun nameAndPurposeHitsComeBeforeBodyHitsAndCarryNoSnippet() {
        val cards = cards()
        val body = cards.create("杂记/周日", html("<p>周日去图书馆看了预算表</p>")).value
        val named = cards.create("财务/年度预算", html("<p>见附表</p>")).value
        val purpose = cards.create("财务/明细", html("<p>x</p>"), purpose = "年度预算明细").value
        val hits = cards.findCards("预算")
        assertEquals(setOf(named, purpose), hits.take(2).map { it.id }.toSet())
        assertEquals(listOf(body), hits.drop(2).map { it.id })
        assertNull(hits.first().snippet)
        assertTrue(hits.last().snippet!!.contains("预算表"))
        assertEquals(setOf(named, purpose), cards.findCards("预算", body = false).map { it.id }.toSet())
    }

    @Test fun aWordMayMatchTheNameWhileAnotherMatchesTheBody() {
        val cards = cards()
        val id = cards.create("Reduction/同步", html("<p>手机和电脑的增量传输</p>")).value
        assertEquals(listOf(id), cards.findCards("Reduction 增量").map { it.id })
    }

    @Test fun markdownBodiesAreSearchedAsReadableText() {
        val cards = cards()
        assertTrue(cards.save("旧卡/笔记", "## 标题\n\n**重点**：看 [这篇文章](https://example.com/x)"))
        val hit = cards.findCards("这篇文章").single()
        assertFalse(hit.snippet!!.contains("**"))
        assertFalse(hit.snippet!!.contains("example.com"))
        assertTrue(cards.findCards("example").isEmpty())
    }

    @Test fun anEditedBodyIsSearchedAsItIsNow() {
        val cards = cards()
        assertTrue(cards.save("卡/甲", html("<p>苹果</p>")))
        assertEquals(1, cards.findCards("苹果").size)
        assertTrue(cards.save("卡/甲", html("<p>香蕉</p>")))
        assertTrue(cards.findCards("苹果").isEmpty())
        assertEquals(1, cards.findCards("香蕉").size)
    }

    @Test fun theSearchToolReturnsSnippetsButNoBodyAndReadingByKeywordStillUsesNames() {
        val cards = cards()
        val id = cards.create("项目/甲", html("<p>里程碑三月完成</p>")).value
        val tools = CardReadTools({ cards }).tools().associateBy { it.spec.name }
        val found = JSONObject(tools.getValue("search_cards").execute(JSONObject().put("query", "里程碑").toString()))
        assertEquals("matches", found.getString("status"))
        val card = found.getJSONArray("cards").getJSONObject(0)
        assertEquals(id, card.getString("id"))
        assertFalse(card.has("text"))
        assertTrue(card.getString("snippet").contains("里程碑"))
        val read = JSONObject(tools.getValue("read_card").execute(JSONObject().put("card_ref", "里程碑").toString()))
        assertEquals("not_found", read.getString("status"))
    }

    /** Records how long a body search over a few thousand cards takes, cold and with the plain-text cache warm. */
    @Test fun searchingThreeThousandCardsStaysQuick() {
        val cards = cards()
        val paragraph = "<p>这是一段用于测速的正文，包含若干中文与 English words，模拟一张普通笔记卡片的长度。</p>"
        repeat(3000) { i -> cards.create("测速/卡$i", html(paragraph.repeat(12) + "<p>编号$i</p>")) }
        fun time(block: () -> Unit): Long { val start = System.nanoTime(); block(); return (System.nanoTime() - start) / 1_000_000 }
        val cold = time { assertEquals(1, cards.findCards("编号2999").size) }
        val warm = time { assertEquals(1, cards.findCards("编号1234").size) }
        val chinese = time { assertEquals(3000, cards.findCards("测速正文").size) }
        File("build").mkdirs()
        File("build/card-search-timing.txt").writeText("cards=3000 cold=${cold}ms warm=${warm}ms broad=${chinese}ms\n")
        assertTrue("warm search took ${warm}ms", warm < 5000)
    }
}
