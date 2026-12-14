package com.mindtravel.reduction.app.desktopsuperagent.host

import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class QueuedCorrectionTest {
    private val host = BetaDispatchIntegrationTest()
    @get:Rule val folder = host.folder

    @Test fun correctWhileWaitingForTheFirstAnswer() {
        host.fixture("queued-correction").use { h ->
            val first = CountDownLatch(1)
            val release = CountDownLatch(1)
            val correction = "说岔了，忽略"
            h.gateway.scriptedTurn = { prompt ->
                if (prompt.optString("text")==correction) MasterTurn(summary="已忽略",spoken="已忽略")
                else {
                    first.countDown()
                    check(release.await(15,TimeUnit.SECONDS))
                    null
                }
            }
            fun received() = h.runtime().store.read.recentTriggers(limit=10).count { it.text==correction }
            val early = try {
                h.submit("请整理刚才的材料")
                assertTrue(first.await(15,TimeUnit.SECONDS))
                h.submit(correction)
                val deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(3)
                while (received()==0 && System.nanoTime()<deadline) Thread.sleep(20)
                received()==1
            } finally { release.countDown() }
            h.await("CQ02") { h.masterToolResults().isNotEmpty() && h.assistantRows().size>=2 }
            val result = JSONObject().put("early",early).put("tickets",h.tickets().size).put("copies",received())
            File("build/queued-correction.json").writeText(result.toString())
            assertTrue("request-correction.md CQ01/CQ02 $result",early && h.tickets().isEmpty() && received()==1)
        }
    }
}
