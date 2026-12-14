package com.mindtravel.reduction.platform.android.mika

import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import kotlin.concurrent.thread
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MikaActionsTest {
    private val id = "dd7d9605-185d-321c-8324-74b5e831f593"
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()

    private fun fixture(status: String, receipt: JSONObject? = null, check: (ToolRegistry) -> Unit) {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon=true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (e: SocketException) {
                    if (server.isClosed) break else throw e
                }
                socket.use {
                    it.soTimeout = 3000
                    val input = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val (method,path) = input.readLine().split(' ')
                    val size = generateSequence { input.readLine() }.takeWhile { line -> line.isNotEmpty() }
                        .findLast { line -> line.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                    val body = ByteArray(size) { input.read().toByte() }.decodeToString()
                    requests.add(path to body)
                    val response = when {
                        method == "POST" && path == "/api/v1/tasks" -> JSONObject().put("task_id", id).put("status", "queued")
                        method == "POST" -> receipt ?: JSONObject().put("task_id", id).put("accepted", true)
                        else -> JSONObject().put("task_id", id).put("status", status)
                    }.toString().toByteArray(Charsets.UTF_8)
                    it.getOutputStream().write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: " +
                        response.size + "\r\n\r\n").toByteArray() + response)
                }
            }
        }
        try {
            check(ToolRegistry(MikaPhonePlugin.tools(server.localPort,"isolated_mika_fixture-token-01234567890") {}))
        } finally {
            server.close()
            worker.join(5000)
            assertFalse(worker.isAlive)
        }
    }

    private fun runTask(goal: String, status: String) = fixture(status) { registry ->
        val input = JSONObject().put("goal", goal).put("request_id", id)
        val queued = registry.executeWithOutcome("mika_phone_task", input.toString())
        assertEquals(queued.text, ToolExecution.Status.SUCCEEDED, queued.status)
        val receipt = JSONObject(queued.text)
        assertEquals("queued",receipt.getString("status"))
        val request = JSONObject(requests.single().second)
        assertEquals(id,request.getString("request_id"))
        assertEquals(setOf("request_id","goal"),request.keySet())
        assertEquals(goal, request.getString("goal"))
        val result = registry.executeWithOutcome("mika_phone_status",
            JSONObject().put("task_id",receipt.getString("task_id")).toString())
        assertEquals(status,JSONObject(result.text).getString("status"))
        assertEquals(listOf("/api/v1/tasks","/api/v1/tasks/$id"),requests.map { it.first })
        if (status == "failed") assertEquals("mika_failed",result.errorCode)
    }

    @Test fun MK01_Queued_MK05_Result() = runTask("播放网易云音乐里的晴天，核实播放状态和播放进度","done")
    @Test fun MK02_Queued_MK07_Rejected() = runTask("暂停网易云音乐","failed")
    @Test fun MK03_Queued_MK06_User() = runTask("在美团外卖搜索牛肉面，只读取店名、菜品、价格和配送费","waiting_for_answer")

    private fun rejected(path: String, reason: String) = fixture("done", JSONObject().put("task_id", id)
        .put("accepted", false).put("reason", reason)) { registry ->
        val queued = registry.executeWithOutcome("mika_phone_task",
            JSONObject().put("goal", "打开时钟").put("request_id", id).toString())
        assertEquals(ToolExecution.Status.SUCCEEDED, queued.status)
        val result = if (path == "cancel")
            registry.executeWithOutcome("mika_phone_cancel", JSONObject().put("task_id", id).toString())
        else registry.executeWithOutcome("mika_phone_reply",
            JSONObject().put("task_id", id).put("action", "steer").put("text", "改成明天").toString())
        assertEquals(ToolExecution.Status.FAILED, result.status)
        assertEquals("mika_rejected", result.errorCode)
        assertTrue(result.text, reason in result.text)
        assertEquals(listOf("/api/v1/tasks", "/api/v1/tasks/$id/$path"), requests.map { it.first })
    }

    @Test fun MK01_Queued_MK08_Denied() = rejected("cancel", "任务已经结束，无法取消")
    @Test fun MK01_Queued_MK09_Denied() = rejected("steer", "任务不在运行中，未加入补充指令")

    @Test fun MK04_Rejected() = fixture("done") { registry ->
        for (input in listOf(
            """{"action":"netease_play","query":"晴天"}""",
            """{"action":"netease_pause"}""",
            """{"query":"晴天"}""",
            """{"goal":""}""",
            JSONObject().put("goal", "长".repeat(4001)).toString()
        )) {
            assertEquals(input,"invalid_arguments",registry.executeWithOutcome("mika_phone_task",input).errorCode)
        }
        for (input in listOf(
            """{"task_id":"$id","action":"lookup","text":"查询"}""",
            """{"task_id":"$id","action":"steer","text":""}"""
        )) {
            assertEquals(input, "invalid_arguments", registry.executeWithOutcome("mika_phone_reply", input).errorCode)
        }
        assertTrue(requests.isEmpty())
    }
}
