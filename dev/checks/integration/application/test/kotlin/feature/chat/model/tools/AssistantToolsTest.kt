package com.mindtravel.reduction.checks.application.feature.chat.model.tools

import com.mindtravel.reduction.plugin.standard.chat.tools.AssistantTools

import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AssistantToolsTest {
    @Test fun sameWorkspaceReplyExplainsValidContinuationWithoutDispatching() {
        val calls = mutableListOf<JSONObject>()
        val permissions = "实验室只能交付完整卡名精确匹配的 实验室/报销/硬盘报销核对；personal 可交付任意卡名"
        val orchestrator = object : ChatTool {
            override val spec = ToolSpec("delegate_task", "", listOf(
                ToolParam("project", permissions, choices = listOf("实验室", "personal")),
                ToolParam("reportPage", ""), ToolParam("sourceReports", "")))
            override fun execute(argumentsJson: String): String {
                val args = JSONObject(argumentsJson)
                calls += args
                return if (args.has("goal")) """{"ticket":"new","status":"queued"}"""
                    else """{"ticket":"previous","orderTitle":"原报销核对","status":"done"}"""
            }
        }
        val tools = ToolRegistry(AssistantTools(orchestrator, { null }, { false }).tools())
        val denied = tools.executeWithOutcome("send_request",
            """{"workspace":"实验室","message":"接续核对","use_reply":"实验室/previous/pinned/0"}""")
        assertEquals(ToolExecution.Status.FAILED, denied.status)
        assertTrue(denied.text.contains("把该回复引用填入 workspace"))
        assertTrue(denied.text.contains("省略 use_reply"))
        assertTrue(denied.text.contains(permissions))
        assertTrue(calls.isEmpty())
        tools.execute("send_request", """{"workspace":"实验室/previous/pinned/0","message":"接续核对"}""")
        assertEquals("实验室", calls.last().getString("project"))
        assertEquals("previous", calls.last().getString("parentTicket"))
        assertEquals("原报销核对", calls.last().getString("orderTitle"))
        assertFalse(calls.last().has("sourceReports"))
    }

    @Test fun forwardPublishedReplyUsesItsHostVersion() {
        val calls = mutableListOf<JSONObject>()
        val orchestrator = object : ChatTool {
            override val spec = ToolSpec("delegate_task","",listOf(
                ToolParam("project","",choices=listOf("demo","personal")),
                ToolParam("reportPage",""),ToolParam("sourceReports","")))
            override fun execute(argumentsJson:String):String {
                val args = JSONObject(argumentsJson)
                calls += args
                return if (args.has("reportPage")) """{"revision":"pinned"}"""
                       else """{"ticket":"new","status":"queued"}"""
            }
        }
        val tools = ToolRegistry(AssistantTools(orchestrator,{ null },{ false }).tools())
        tools.execute("send_request","""{"workspace":"personal","message":"根据原汇报制卡","use_reply":"demo/report//0"}""")
        val frozen = calls.last().getJSONArray("sourceReports").getJSONObject(0)
        assertEquals("demo", frozen.getString("project"))
        assertEquals("report", frozen.getString("ticket"))
        assertEquals("pinned", frozen.getString("revision"))
    }

    @Test fun publicFunctionsHideDispatchAndKeepResultsReadable() {
        val calls = mutableListOf<JSONObject>()
        val orchestrator = object : ChatTool {
            override val spec = ToolSpec("delegate_task", "", listOf(
                ToolParam("project", "", choices = listOf("personal")), ToolParam("reportPage", "")))
            override fun execute(argumentsJson: String): String {
                val args = JSONObject(argumentsJson)
                calls += args
                return when {
                    args.has("goal") -> """{"ticket":"abc","status":"queued"}"""
                    args.has("received") -> """{"received":true}"""
                    args.optInt("reportPage", -1) == 0 -> """{"markdown":"第一页","revision":"v1","nextPage":1}"""
                    args.has("reportPage") -> """{"markdown":"第二页","revision":"v1"}"""
                    else -> """{"ticket":"abc","status":"done","cardDeliveries":[{"title":"笔记","href":"#card=published-id"},{"title":"尚未发布"}]}"""
                }
            }
        }
        val host = AssistantTools(orchestrator, { "正文" }, { it == "用户指定" })
        val tools = ToolRegistry(host.tools())
        assertEquals(mapOf("send_request" to listOf("workspace","message"), "read_result" to listOf("reply_ref"),
            "read_card" to listOf("card_ref")), tools.specs().associate { it.name to it.parameters.map { p -> p.name } })
        val response = JSONObject(tools.execute("send_request", """{"workspace":"personal","message":"比较两页"}"""))
        assertEquals(setOf("project","goal"), calls.single().keys().asSequence().toSet())
        assertEquals(ToolExecution.Status.FAILED, tools.executeWithOutcome("read_card", """{"card_ref":"私密"}""").status)
        assertEquals("正文", tools.execute("read_card", """{"card_ref":"用户指定"}"""))
        val first = JSONObject(tools.execute("read_result", JSONObject().put("reply_ref",response.getString("reply_ref")).toString()))
        assertEquals("第一页", first.getString("result"))
        assertFalse(calls.any { it.has("received") })
        val last = JSONObject(tools.execute("read_result", JSONObject().put("reply_ref",first.getString("next")).toString()))
        assertEquals("第二页", last.getString("result"))
        val code = "`[示例](#card=published-id)`"
        assertEquals(code + "\n\n[笔记](#card=published-id)",host.completeReply(code))
        val linked = "已交付[另一个标签](#card=published-id)。"
        assertEquals(linked,host.completeReply(linked))
        assertEquals("结果\n\n[笔记](#card=published-id)\n\n【详情】细节",host.completeReply("结果【详情】细节"))
        assertEquals("v1", calls.last().getString("revision"))
        assertTrue(calls.last().getBoolean("received"))
        assertEquals("正文", tools.execute("read_card", """{"card_ref":"#card=published-id"}"""))
        assertEquals(ToolExecution.Status.FAILED, tools.executeWithOutcome("read_card", """{"card_ref":"尚未发布"}""").status)
        assertEquals(ToolExecution.Status.FAILED, tools.executeWithOutcome("send_request",
            """{"workspace":"personal","message":"查看","action":"cancel"}""").status)
    }
}
