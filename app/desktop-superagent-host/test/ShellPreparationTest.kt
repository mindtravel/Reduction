package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*

class ShellPreparationTest {
    @Test(timeout = 5000) fun queuedWorkCanStartFailOrStopWithoutRedispatch() {
        val clock = Executors.newSingleThreadScheduledExecutor()
        val queue = LinkedBlockingQueue<Runnable>()
        val jobs = SuperAgentShellJobs({ queue.add(it) }, clock)
        try {
            for (id in listOf("start", "stop", "fail")) {
                val notices = mutableListOf<JSONObject>()
                var launches = 0
                val receipt = jobs.start(id, "owner", null, "report", 10, CancelSignal(), {}, {},
                    { notices.add(it); CompletableFuture.completedFuture(Unit) }) { _, started ->
                    if (id == "fail") throw ToolProblem("permission", "revoked")
                    started()
                    launches++
                    assertEquals("SJ11", "started", JSONObject(jobs.output(id, "owner", null, 0, CancelSignal())).getString("phase"))
                    HarnessToolResult("report", true)
                }
                assertEquals("SJ10", "preparing", JSONObject(receipt.text).getString("phase"))
                assertEquals(id, JSONObject(receipt.text).getString("job_id"))
                if (id == "stop") jobs.requestKill(id, "owner", null)
                queue.remove().run()
                val view = JSONObject(jobs.output(id, "owner", null, 0, CancelSignal()))
                assertEquals(if (id == "start") 1 else 0, launches)
                assertEquals(if (id == "stop") 0 else 1, notices.size)
                when (id) {
                    "start" -> assertEquals("completed", view.getString("status"))
                    "stop" -> assertEquals("SJ12", "cancelled", view.getString("status"))
                    "fail" -> {
                        val result = view.getJSONObject("result")
                        assertEquals("SJ13", "permission", result.getString("error"))
                        val text = result.getString("output")
                        assertTrue(text, text.startsWith(ModelText.text("runtime/tool/failure/prefix")))
                        assertTrue(text, text.contains("revoked"))
                        assertTrue(text, text.contains("没有执行"))
                    }
                }
            }
            assertTrue(queue.isEmpty())
            jobs.stop().toCompletableFuture().join()
        } finally { clock.shutdownNow() }
    }
}
