package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolExposure
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopMcpTest {
    @get:Rule val root = TemporaryFolder()

    @Test fun picturesBelongOnlyToTheCallThatReturnedThem() {
        val plugins=ToolPlugins(root.newFolder(),DesktopMcp({true}) { _,_,args,_ ->
            if(args.getString("keyword")=="poster")
                "RD_MEDIA_V1\n" + """{"text":"note","images":[{"name":"poster","mediaType":"image/png","base64":"iVBORw0KGgo="}]}"""
            else "RD_MEDIA_V1\n" + """{"text":"text only","images":[{"mediaType":"text/html","base64":"x"}]}"""
        })
        val registry=plugins.assistantTools(AssistantToolExposure.LOCAL).registry
        fun read(q:String)=registry.executeTool(com.mindtravel.reduction.runtime.api.model.ToolCall(q,"xhs_search_feeds",
            JSONObject().put("keyword",q).toString()),"e-$q","r",null)
        val result=read("poster")
        assertEquals("note",result.execution.text)
        assertEquals("image/png",result.pictures.single().mediaType)
        val next=read("next")
        assertTrue(next.pictures.isEmpty())
        assertEquals("text only",next.execution.text)
        println("VI01=Illustrated VI02=TextOnly")
    }

    @Test fun localSearchUsesTheSharedSwitch() {
        var enabled=true
        val service=com.mindtravel.reduction.app.desktopcommon.host.DesktopSearch(
            com.mindtravel.reduction.plugin.tool.support.IntegrationConfig(root.newFile().also{it.writeText("{}")}),
            { com.mindtravel.reduction.runtime.config.AppSettings(webSearchEnabled=enabled) })
        val plugins=ToolPlugins(root.newFolder(),search=service)
        fun tools()=plugins.assistantTools(AssistantToolExposure.LOCAL).tools
        val retained=tools().single { it.spec.name=="web_search" }
        val grant=TicketGrant(groups=setOf(TicketGrant.SEARCH_READ,"plugin.read")).readOnly()
        val main=WorkspaceTools({ WorkspaceGrant() }, {}, { grant }, interactive=true)
        main.registerHostedTool(retained,"search",true,service::enabled)
        val other=object : com.mindtravel.reduction.runtime.loading.tool.ChatTool by retained {
            override val spec=retained.spec.copy(name="other_read")
        }
        main.registerHostedTool(other,"other",true,service::enabled)
        assertEquals(setOf("web_search"),main.enabled(listOf("web_search","other_read")).toSet())
        assertFalse("web_search" in plugins.assistantTools(AssistantToolExposure.PAIRED_PHONE).registry)
        enabled=false
        assertTrue(main.enabled(listOf("web_search")).isEmpty())
        assertFalse(tools().any { it.spec.name=="web_search" })
        assertEquals("permission",assertThrows(ToolProblem::class.java) { retained.execute("""{"query":"test"}""") }.code)
        println("WS01=Offered WS02=Blocked")
    }

    @Test fun voiceAndChatUseSameGroupAndRecheckRevocation() {
        val trace = mutableListOf<String>()
        val server = "xhs"
        val name = "xhs_search_feeds"
        var calls = 0
        val plugins = ToolPlugins(root.newFolder(), DesktopMcp({ true }) { id, method, args, _ ->
            calls++
            assertEquals(server, id)
            assertEquals("search_feeds", method)
            assertEquals(setOf("keyword"),args.keySet())
            if (args.getString("keyword") == "offline") throw ToolProblem("unavailable","未连接")
            "露营笔记"
        })
        fun voice() = plugins.assistantTools(AssistantToolExposure.LOCAL).registry
        fun toggle(on: Boolean) { plugins.settings(JSONObject().put("id","mcp-xhs").put("enabled",on)) }
        val group = "mcp.xhs.read"
        val input = JSONObject().put("keyword","露营").toString()
        val grant = TicketGrant(groups=plugins.mcpReadGroups()).readOnly()
        assertTrue(group in grant.groups)
        assertFalse("mcp.outlook.read" in grant.groups)
        val catalog = WorkspaceTools({ WorkspaceGrant() }, {}, { grant })
        plugins.registerNativeTools(catalog)
        val retained = catalog.tools.single { it.spec.name == name }
        assertTrue(name in catalog.enabled(listOf(name)))
        assertFalse(name in plugins.assistantTools(AssistantToolExposure.PAIRED_PHONE).registry)
        val live = voice()
        assertTrue(name in live)
        trace += "V01=Offered"
        assertEquals("露营笔记",retained.execute(input))
        assertEquals("露营笔记",live.execute(name,input))
        trace += "V03=Returned"
        assertThrows(ToolProblem::class.java) { retained.execute("""{"keyword":"offline"}""") }
        trace += "V05=Offline"
        toggle(false)
        assertFalse(name in voice())
        assertTrue(catalog.enabled(listOf(name)).isEmpty())
        trace += "V02=Stopped"
        assertThrows(ToolProblem::class.java) { retained.execute(input) }
        assertEquals(3,calls)
        trace += "V04=Stopped"
        toggle(true)
        assertTrue(name in voice())
        println("MCP_TRACE " + trace.joinToString(" "))
    }
}
