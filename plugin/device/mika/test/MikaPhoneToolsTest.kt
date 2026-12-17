package com.mindtravel.reduction.plugin.device.mika

import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MikaPhoneToolsTest {
    private val id = "dd7d9605-185d-321c-8324-74b5e831f593"

    @Test fun rejectedReceiptsFailWithMikaReason() {
        val reason = "任务已经结束，无法取消"
        val calls = mutableListOf<String>()
        val transport = object : MikaTransport {
            override fun check() = JSONObject()
            override fun run(requestId: String, goal: String) = JSONObject()
            override fun status(taskId: String, waitSeconds: Int?) = JSONObject()
            override fun reply(taskId: String, action: String, text: String): JSONObject {
                calls += "reply:$taskId:$action:$text"
                return JSONObject().put("task_id", taskId).put("accepted", false).put("reason", "任务不在运行中")
            }
            override fun cancel(taskId: String): JSONObject {
                calls += "cancel:$taskId"
                return JSONObject().put("task_id", taskId).put("accepted", false).put("reason", reason)
            }
        }
        val tools = MikaPhoneTools(transport).tools().associateBy { it.spec.name }

        val cancel = tools.getValue("mika_phone_cancel").executeWithOutcome(JSONObject().put("task_id", id).toString())
        assertEquals(ToolExecution.Status.FAILED, cancel.status)
        assertEquals("mika_rejected", cancel.errorCode)
        assertTrue(cancel.text, reason in cancel.text)

        val steer = tools.getValue("mika_phone_reply").executeWithOutcome(
            JSONObject().put("task_id", id).put("action", "steer").put("text", "改成明天").toString())
        assertEquals(ToolExecution.Status.FAILED, steer.status)
        assertEquals("mika_rejected", steer.errorCode)
        assertTrue(steer.text, "任务不在运行中" in steer.text)
        assertEquals(listOf("cancel:$id", "reply:$id:steer:改成明天"), calls)
    }

    @Test fun aTransportProblemUsesTheSharedFailureText() {
        val transport = object : MikaTransport {
            override fun check(): JSONObject = throw ToolProblem("cli_unavailable", "CLI 不在")
            override fun run(requestId: String, goal: String) = JSONObject()
            override fun status(taskId: String, waitSeconds: Int?) = JSONObject()
            override fun reply(taskId: String, action: String, text: String) = JSONObject()
            override fun cancel(taskId: String) = JSONObject()
        }
        val tools = MikaPhoneTools(transport).tools().associateBy { it.spec.name }
        val failed = tools.getValue("mika_phone_status").executeWithOutcome("{}")
        assertEquals(ToolExecution.Status.FAILED, failed.status)
        assertEquals("cli_unavailable", failed.errorCode)
        assertTrue(failed.text, failed.text.startsWith(ModelText.text("runtime/tool/failure/prefix")))
        assertTrue(failed.text, failed.text.contains("CLI 不在"))
        assertTrue(failed.text, failed.text.contains("没有执行"))
    }

    @Test fun oneDeclarationAcceptsOnlyGoal() {
        val transport = object : MikaTransport {
            override fun check() = JSONObject()
            override fun run(requestId: String, goal: String) = JSONObject().put("task_id", requestId).put("status", "queued")
            override fun status(taskId: String, waitSeconds: Int?) = JSONObject().put("task_id", taskId).put("status", "done")
            override fun reply(taskId: String, action: String, text: String) = JSONObject()
            override fun cancel(taskId: String) = JSONObject()
        }
        val tools = MikaPhoneTools(transport).tools()
        assertEquals(listOf("mika_phone_task", "mika_phone_status", "mika_phone_reply", "mika_phone_cancel"),
            tools.map { it.spec.name })
        val task = tools.single { it.spec.name == "mika_phone_task" }
        val rejected = runCatching { task.executeWithOutcome("""{"action":"netease_play","query":"晴天"}""") }
        assertTrue(rejected.isFailure)
        val queued = task.executeWithOutcome("""{"goal":"播放晴天","request_id":"$id"}""")
        assertEquals(ToolExecution.Status.SUCCEEDED, queued.status)
        assertEquals(id, JSONObject(queued.text).getString("task_id"))
    }
}
