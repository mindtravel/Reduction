package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.standard.cards.format.CardComponents
import com.mindtravel.reduction.runtime.api.diagnostics.WorkspaceStageProbe
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * One "change a card" request end to end with a fake model that does what its prompts and messages
 * ask: it reads a changed card back when the delivery rule says so, and reads the full report when
 * the relayed summary was cut. The counts are what the long path costs.
 */
class LeanPathCountTest {
    private val host = BetaDispatchIntegrationTest()
    @get:Rule val folder = host.folder

    data class Counts(val modelCalls: Int, val originalCopies: Int, val authorizationReads: Int, val readBacks: Int,
                      val detail: JSONObject = JSONObject()) {
        fun json() = JSONObject().put("modelCalls", modelCalls).put("originalCopies", originalCopies)
            .put("authorizationReads", authorizationReads).put("readBacks", readBacks).put("detail", detail)
    }

    fun changeOneCard(): Counts {
        val stages = ConcurrentHashMap<String, AtomicInteger>()
        host.fixture("lean-path", conversationDiagnostics = true).use { h ->
            val name = "计划/本周"
            val initial = "<!doctype html><html><head></head><body><p>本周计划</p><p>周三：组会</p></body></html>"
            val id = h.cards.create(name, initial).value
            val ref = CardComponents.apply(JSONObject().put("source", initial).put("cardId", id))
                .getJSONArray("blocks").getJSONObject(1).getString("ref")
            val readBacks = AtomicInteger()
            val masterReads = AtomicInteger()
            h.gateway.workerCallsFirst = "card" to JSONObject().put("card", id)
                .put("do", JSONObject().put("ref", ref).put("old", "周三：组会").put("text", "周三：组会；周四：讲座")).toString()
            h.gateway.workerCall = { round ->
                if (round == 2 && h.gateway.workerSystemPrompts.last().contains("read each changed card back")) {
                    readBacks.incrementAndGet()
                    "card" to JSONObject().put("card", id).toString()
                } else null
            }
            h.gateway.workerReport = JSONObject().put("state", "ready")
                .put("summary", "已把讲座加到计划卡「$name」的周四。" + "核对说明。".repeat(140))
                .put("deliverables", JSONArray().put(JSONObject().put("kind", "card").put("name", name)))
            h.gateway.masterTurn = { request, onEvent ->
                val last = request.messages.lastOrNull { it.role == com.mindtravel.reduction.runtime.api.model.Role.USER }?.content.orEmpty()
                val report = runCatching { JSONObject(last) }.getOrNull()
                if (report?.optString("kind") == "worker_report" && report.has("read") && masterReads.get() == 0) {
                    masterReads.incrementAndGet()
                    onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "orchestrator_read",
                        JSONObject().put("resource", report.getString("read")).toString()))
                    true
                } else false
            }
            h.gateway.workerGate.countDown()
            WorkspaceStageProbe.sink = { stage, _ -> stages.getOrPut(stage) { AtomicInteger() }.incrementAndGet() }
            try {
                h.submit("把讲座加到计划卡 lean-marker-7f3a")
                h.await("worker result line", 30_000) { h.resultRows().size == 1 }
                var seen = -1
                h.await("quiet") {
                    val now = h.gateway.masterTools.size + h.gateway.workerTools.size
                    (now == seen).also { seen = now; Thread.sleep(400) }
                }
            } finally { WorkspaceStageProbe.sink = null }
            val marker = "lean-marker-7f3a".toByteArray(Charsets.UTF_8)
            val diagnostics = File(h.data, "diagnostics")
            val holding = diagnostics.walkTopDown().filter { it.isFile && contains(it.readBytes(), marker) }.toList()
            val copies = holding.size
            val holders = JSONArray(holding.map { file -> file.readText().let { text ->
                text.substring(maxOf(0, text.indexOf("lean-marker-7f3a") - 120), text.indexOf("lean-marker-7f3a")) } })
            val verified = h.runtime().store.keys("report-deliverables:").size
            return Counts(h.gateway.masterTools.size + h.gateway.workerTools.size, copies,
                (stages["ticket.validate"]?.get() ?: 0) + (stages["grant.parse"]?.get() ?: 0),
                readBacks.get() + verified, JSONObject().put("masterCalls", h.gateway.masterTools.size)
                    .put("workerCalls", h.gateway.workerTools.size).put("ticketReads", stages["ticket.validate"]?.get() ?: 0)
                    .put("grantParses", stages["grant.parse"]?.get() ?: 0).put("modelReadBacks", readBacks.get())
                    .put("masterReportReads", masterReads.get()).put("hostVerifications", verified).put("originalHolders", holders))
        }
    }

    private fun contains(bytes: ByteArray, needle: ByteArray): Boolean {
        outer@ for (start in 0..bytes.size - needle.size) {
            for (index in needle.indices) if (bytes[start + index] != needle[index]) continue@outer
            return true
        }
        return false
    }

    @Test fun changingOneCardCostsLessThanTheLongPath() {
        val counts = changeOneCard()
        println("lean-path counts: " + counts.json())
        File("build/lean-path-counts.json").writeText(counts.json().toString())
        // Measured on the same test before the redundant steps were removed (beta 862c1dbc).
        val before = Counts(modelCalls = 6, originalCopies = 3, authorizationReads = 256, readBacks = 2)
        assertTrue("model calls ${counts.modelCalls}", counts.modelCalls < before.modelCalls)
        assertTrue("original copies ${counts.originalCopies}", counts.originalCopies < before.originalCopies)
        assertTrue("authorization reads ${counts.authorizationReads}", counts.authorizationReads < before.authorizationReads)
        assertTrue("read-backs ${counts.readBacks}", counts.readBacks < before.readBacks)
    }

    /** Fewer reads must not make a stop slower: the next card edit after a stop does not land. */
    @Test fun aStoppedTicketDoesNotWriteItsNextCardEdit() {
        host.fixture("lean-stop").use { h ->
            val name = "计划/停止"
            val initial = "<!doctype html><html><head></head><body><p>本周计划</p><p>原文</p></body></html>"
            val id = h.cards.create(name, initial).value
            fun edit(old: String, text: String): String {
                val current = requireNotNull(h.cards.document(id))
                val ref = CardComponents.apply(JSONObject().put("source", current).put("cardId", id))
                    .getJSONArray("blocks").getJSONObject(1).getString("ref")
                return JSONObject().put("card", id).put("do", JSONObject().put("ref", ref).put("old", old).put("text", text)).toString()
            }
            h.gateway.workerCallsFirst = "card" to edit("原文", "第一次")
            h.gateway.workerBeforeRound = { round ->
                if (round == 2) {
                    val ticket = h.tickets().single().id
                    Thread { runCatching { h.change(ticket, "cancel") } }.start()
                    h.await("ticket stopped") { h.tickets().single().ended != null }
                }
            }
            h.gateway.workerCall = { round -> if (round == 2) "card" to edit("第一次", "停止之后") else null }
            h.gateway.workerGate.countDown()
            h.submit("改计划卡")
            h.await("ticket stopped") { h.tickets().singleOrNull()?.ended != null }
            h.await("first edit") { h.cards.document(id)?.contains("第一次") == true }
            Thread.sleep(1500)
            assertFalse("an edit after the stop was written", h.cards.document(id)!!.contains("停止之后"))
        }
    }
}
