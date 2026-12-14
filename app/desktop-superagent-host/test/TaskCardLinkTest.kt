package com.mindtravel.reduction.app.desktopsuperagent.host

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TaskCardLinkTest {
    private val host = BetaDispatchIntegrationTest()
    @get:Rule val folder = host.folder

    @Test fun resultBeforeSummary() {
        host.fixture("early-card").use { fixture ->
            val name = "验收/可打开的成品"
            val id = fixture.createCard(name)
            val writing = CountDownLatch(1)
            val finish = CountDownLatch(1)
            fixture.gateway.workerReport = JSONObject().put("state","ready").put("summary","已整理")
                .put("deliverables",JSONArray().put(JSONObject().put("kind","card").put("name",name)))
            fixture.gateway.scriptedTurn = { prompt ->
                if (prompt.optString("kind") == "worker_report") {
                    writing.countDown()
                    finish.await(20, TimeUnit.SECONDS)
                }
                null
            }
            val trace = JSONArray()
            fun observe(edge: String, visible: Boolean) {
                val links = fixture.taskRows().getJSONObject(0).optJSONObject("resultCards") ?: JSONObject()
                assertEquals("superagent-delivery.md $edge",if (visible) mapOf(id to name) else emptyMap(),links.toMap())
                trace.put(JSONObject().put("event",edge).put("state",if (links.isEmpty) "Hidden" else "Visible"))
            }
            try {
                fixture.submit("请整理一张笔记卡片")
                fixture.await("CL01") { fixture.tickets().size == 1 }
                observe("CL01",false)
                fixture.gateway.workerGate.countDown()
                assertTrue("CL02 summary not requested",writing.await(20,TimeUnit.SECONDS))
                observe("CL02",true)
                observe("CL03",true)
                assertTrue(fixture.cards.delete(name))
                fixture.createCard(name)
                observe("CL04",false)
                File("build/task-card-links.json").writeText(trace.toString())
            } finally { finish.countDown() }
        }
    }
}
