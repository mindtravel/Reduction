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

    private fun fixture(status: String, check: (ToolRegistry) -> Unit) {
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
                    val result = if (method == "POST") "queued" else status
                    val response = JSONObject().put("task_id",id).put("status",result).toString()
                    it.getOutputStream().write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: " +
                        response.length + "\r\n\r\n" + response).toByteArray())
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

    private fun runTask(action: String, query: String?, status: String, vararg expected: String) = fixture(status) { registry ->
        val input = JSONObject().put("action",action).put("request_id",id).put("query",query)
        val queued = registry.executeWithOutcome("mika_phone_task", input.toString())
        assertEquals(queued.text,ToolExecution.Status.SUCCEEDED,queued.status)
        val receipt = JSONObject(queued.text)
        assertEquals("queued",receipt.getString("status"))
        val request = JSONObject(requests.single().second)
        assertEquals(id,request.getString("request_id"))
        assertEquals(setOf("request_id","goal"),request.keySet())
        val goal = request.getString("goal")
        for (word in expected) assertTrue(goal,word in goal)
        val result = registry.executeWithOutcome("mika_phone_status",
            JSONObject().put("task_id",receipt.getString("task_id")).toString())
        assertEquals(status,JSONObject(result.text).getString("status"))
        assertEquals(listOf("/api/v1/tasks","/api/v1/tasks/$id"),requests.map { it.first })
        if (status == "failed") assertEquals("mika_failed",result.errorCode)
    }

    @Test fun MK01_Queued_MK05_Result() = runTask("netease_play","晴天","done","网易云音乐","后台","晴天","播放进度")
    @Test fun MK02_Queued_MK07_Rejected() = runTask("netease_pause",null,"failed","网易云音乐","暂停","后台")
    @Test fun MK03_Queued_MK06_User() = runTask("meituan_search","牛肉面","waiting_for_answer","美团外卖","牛肉面","禁止加购","提交","支付")

    @Test fun MK04_Rejected() = fixture("done") { registry ->
        for (input in listOf(
            """{"action":"netease_pause","goal":"继续"}""",
            """{"action":"netease_pause","query":"其他任务"}""",
            """{"action":"meituan_search"}""",
            """{"action":"meituan_search","query":"牛肉面\\n提交订单"}""",
            """{"action":"meituan_search","query":"立即支付"}""",
            """{"action":"meituan_order"}""",
            """{"goal":"在美团直接下单"}"""
        )) {
            assertEquals(input,"invalid_arguments",registry.executeWithOutcome("mika_phone_task",input).errorCode)
        }
        assertEquals("invalid_arguments", registry.executeWithOutcome("mika_phone_reply",
            """{"task_id":"$id","action":"steer","text":"提交订单"}""").errorCode)
        assertTrue(requests.isEmpty())
    }
}
