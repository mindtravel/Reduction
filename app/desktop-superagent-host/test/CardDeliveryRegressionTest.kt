package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.core.latestReport
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Keep this portable to the original beta tree. The scripted gateway reads the advertised tool fields. */
class CardDeliveryRegressionTest {
    private val host = BetaDispatchIntegrationTest()
    @get:Rule val folder = host.folder

    private data class Case(
        val edge: String,
        val text: String,
        val declared: List<String>?,
        val card: String?,
        val createCard: Boolean = true,
        val slides: String? = null,
        val refusal: String? = null,
    )

    private val deck = "<script>const slides=[{\"draw\":\"node('内容页',0,0)\"},{\"draw\":\"node('结束页',0,0)\"}];\n" +
        "</script><script type=\"application/json\" id=\"card-pages\">{\"drawings\":[" +
        "\"<svg><text data-slot='0'>内容页</text></svg>\",\"<svg><text data-slot='0'>结束页</text></svg>\"]}</script>"

    @Test fun checkedReport() {
        val evidence = JSONArray()
        val observed = mutableListOf<Pair<Case, JSONObject>>()
        val cases = listOf(
            Case("CEK01", "把 HTML 演示放进卡片，要求在卡内播放并编辑", listOf("slides"), "验收/正文",
                refusal = "缺少卡内可播放编辑的演示"),
            Case("CEK02", "整理一张普通笔记卡片，讨论如何实现演示播放，不需要在卡内编辑", null, "验收/正文"),
            Case("CEK03", "下载这篇论文，做成中英逐页对照卡片", null, "验收/正文"),
            Case("CEK04", "交一张不存在的卡", null, "验收/缺少", createCard = false,
                refusal = "卡库里没有这张卡"),
            Case("CEK05", "把演示放进卡片，要求在卡内播放并编辑", listOf("slides"), "验收/演示", slides = deck)
        )
        for (case in cases) {
            val fixture = host.fixture(case.edge)
            fixture.use {
                val gateway = fixture.gateway
                gateway.acceptDeliverables = case.declared
                if (case.createCard && case.card != null) {
                    fixture.cards.create(case.card, "<p>fixture</p>")
                    if (case.slides != null) {
                        val ref = fixture.cards.attach(case.card, "演示.html", "text/html",
                            case.slides.toByteArray(Charsets.UTF_8).inputStream())
                        check(fixture.cards.save(case.card,
                            "<section data-card-attachment-block data-slides><a data-asset=\"a_${ref.id.value}\">演示.html</a></section>"))
                    }
                }
                val declared = JSONArray()
                if (case.card != null) declared.put(JSONObject().put("kind", "card").put("name", case.card))
                gateway.workerReport = JSONObject().put("state", "ready").put("summary", "只交这一张卡")
                    .put("deliverables", declared)
                fixture.submit(case.text)
                gateway.workerGate.countDown()
                val results = gateway.workerToolResults
                val deadline = System.nanoTime() + 30_000_000_000L
                var accepted: Boolean
                var refused: Boolean
                do {
                    val ticket = fixture.tickets().firstOrNull()
                    accepted = ticket?.let(::latestReport)?.state == "ready"
                    refused = results.any { "报告没有提交" in it.toString() }
                    if (accepted || refused) break
                    Thread.sleep(30)
                } while (System.nanoTime() < deadline)
                val refusal = results.firstOrNull { "报告没有提交" in it.toString() }.orEmpty()
                val row = JSONObject().put("event", case.edge).put("accepted", accepted).put("refused", refused)
                    .put("refusal", refusal.take(300))
                    .put("advertised", "deliverables" in gateway.routeFields)
                    .put("workerSawDeclaration", gateway.workerRequests.any { "\"deliverables\":[\"slides\"]" in it })
                evidence.put(row)
                observed += case to row
            }
        }
        File("build/card-delivery.json").writeText(evidence.toString())
        for ((case, row) in observed) {
            val accepted = row.getBoolean("accepted")
            val refused = row.getBoolean("refused")
            val refusal = row.getString("refusal")
            assertEquals("${case.edge}: accepted and refused disagree", !accepted, refused)
            assertTrue("${case.edge}: ${case.refusal ?: "should be accepted"}",
                if (case.refusal == null) accepted else refused && case.refusal in refusal)
            if (case.declared != null) {
                assertTrue("${case.edge}: task description did not show the declaration",
                    row.getBoolean("workerSawDeclaration"))
            }
        }
        assertTrue("deliverables declaration missing from advertised route fields",
            evidence.filterIsInstance<JSONObject>().all { it.getBoolean("advertised") })
    }
}
