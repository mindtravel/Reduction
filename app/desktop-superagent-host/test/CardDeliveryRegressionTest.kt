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

    @Test fun checkedReport() {
        val evidence = JSONArray()
        val paper = "下载这篇论文，做成中英逐页对照卡片"
        for ((edge, text) in listOf(
            "CEK01" to paper,
            "CEK02" to "把 HTML 演示放进卡片，要求在卡内播放并编辑",
            "CEK03" to paper,
            "CEK04" to "整理一张普通笔记卡片，讨论如何实现演示播放，不需要在卡内编辑",
            "CEK09" to "下载论文fairy2i，用paper helper做成中英标注",
            "CEK10" to "放在卡片内能直接编辑"
        )) {
            val fixture = host.fixture(edge)
            fixture.use {
                val name = "验收/正文"
                fixture.createCard(name)
                val gateway = fixture.gateway
                val declared = JSONArray()
                if (edge != "CEK03") declared.put(JSONObject().put("kind","card").put("name",name))
                gateway.workerReport = JSONObject().put("state","ready").put("summary","只交普通文字")
                    .put("deliverables",declared)
                if (edge=="CEK10") fixture.submitAttachment(text,"演示.html",
                    """<script>const slides=[{"draw":"node('一')"},{"draw":"node('二')"}];</script>""")
                else fixture.submit(text)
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
                evidence.put(JSONObject().put("event",edge).put("accepted",accepted).put("refused",refused))
            }
        }
        File("build/card-delivery.json").writeText(evidence.toString())
        val failures=evidence.filterIsInstance<JSONObject>().filter { row ->
            val accepted=row.getBoolean("accepted")
            accepted==row.getBoolean("refused") || accepted!=(row.getString("event")=="CEK04")
        }
        assertTrue("card-delivery-check.md $failures",failures.isEmpty())
    }
}
