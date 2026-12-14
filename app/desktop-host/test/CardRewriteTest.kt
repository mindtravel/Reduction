package com.mindtravel.reduction.app.desktophost

import com.mindtravel.reduction.plugin.standard.cards.model.CardModelJobs
import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.config.AppSettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

class CardRewriteTest {
    private class Fixture(val answer: String) : ModelSession {
        val active = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val closed = CountDownLatch(1)
        lateinit var observed: ModelInput
        override val binding = ModelBinding("fixture","fixture","fixture")
        override fun negotiate(input: ModelInput) = ModelPlan(ToolEnforcement.NONE)
        override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
            observed = input
            input.cancellation.onCancel { proceed.countDown() }
            active.countDown()
            check(proceed.await(5, SECONDS))
            emit(ChatStreamEvent.Content(answer))
            emit(ChatStreamEvent.Finished("stop"))
            emit(ChatStreamEvent.Done)
        }
        override fun importContinuation(value: ModelContinuation) = error("no history")
        override fun exportContinuation(): ModelContinuation? = null
        override fun close() { closed.countDown() }
    }
    private val base = AppSettings()
    private val profile = base.roleModels.assistant
    private val settings = base.copy(roleModels = base.roleModels.copy(assistant=profile.copy(plugin="deepseek",
        apis=profile.apis + ("deepseek" to ModelApi("https://fixture.invalid","test","offline")))))
    private val request = """{"text":"主助手","instruction":"改成总协调"}"""
    private fun waitForResult(results: java.util.concurrent.LinkedBlockingQueue<String>): JSONObject =
        JSONObject(results.poll(5, SECONDS) ?: error("no result"))

    @Test fun actions() {
        val traces = JSONArray()
        for (answer in listOf("""{"text":"总协调"}""", "secret", """{"text":"secret","extra":1}""", "cancel")) {
            val fixture = Fixture(answer)
            val results = java.util.concurrent.LinkedBlockingQueue<String>()
            val trace = JSONArray()
            fun event(id: String,state: String) { trace.put(JSONObject().put("event",id).put("state",state)) }
            val jobs = CardModelJobs({fixture},{settings}) { _, result -> results.add(result) }
            val id = jobs.startRewrite(request)
            assertTrue(id.isNotBlank() && fixture.active.await(5, SECONDS))
            assertTrue(fixture.observed.tools.isEmpty())
            assertEquals(2, fixture.observed.messages.size)
            val sent = JSONObject(requireNotNull(fixture.observed.messages.last().content))
            assertEquals(2,sent.length())
            assertEquals("主助手",sent.getString("text"))
            assertEquals("改成总协调",sent.getString("instruction"))
            event("RW01","Waiting")
            val release = if (answer=="cancel") {
                jobs.cancel(id)
                assertTrue(fixture.observed.cancellation.isCancelled)
                Thread.sleep(50)
                assertNull(results.poll())
                "RW05"
            } else {
                fixture.proceed.countDown()
                val result = waitForResult(results)
                assertEquals(1,result.length())
                if (answer.contains("总协调")) {
                    assertEquals("总协调",result.getString("text"))
                    event("RW03","Returned")
                    "RW06"
                } else {
                    assertFalse(result.getString("error").contains("secret"))
                    event("RW04","Failed")
                    "RW07"
                }
            }
            jobs.cancel(id)
            assertTrue(fixture.closed.await(5, SECONDS))
            assertNull(results.poll())
            event(release,"Released")
            traces.put(trace)
        }
        System.getenv("REDUCTION_REWRITE_TRACE")?.let { File(it).writeText(traces.toString()) }
    }

    @Test fun rejectsExtraContextAndPreservesTranslation() {
        val fixture = Fixture("""["中文"]""")
        val results = java.util.concurrent.LinkedBlockingQueue<String>()
        val jobs = CardModelJobs({fixture},{settings}) { _, result -> results.add(result) }
        assertThrows(IllegalArgumentException::class.java) { jobs.startRewrite(JSONObject(request).put("history","secret").toString()) }
        assertThrows(IllegalArgumentException::class.java) { jobs.startRewrite(JSONObject(request).put("text",1).toString()) }
        val id = jobs.startTranslation("""["English"]""")
        fixture.proceed.countDown()
        assertEquals("中文",waitForResult(results).getJSONArray("translations").getString(0))
        jobs.cancel(id)
        assertTrue(fixture.closed.await(5,SECONDS))
    }
}
