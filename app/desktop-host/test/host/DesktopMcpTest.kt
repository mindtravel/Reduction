package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolExposure
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DesktopMcpTest {
    @get:Rule val root = TemporaryFolder()

    @Test fun picturesBelongOnlyToTheCallThatReturnedThem() {
        val plugins=ToolPlugins(root.newFolder(),DesktopMcp({true}, query = { _,_,args,_ ->
            if(args.getString("keyword")=="poster")
                McpReply("note", listOf(ChatImage("poster","image/png","iVBORw0KGgo=")))
            else McpReply("text only")
        }))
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
        var present = true
        val plugins = ToolPlugins(root.newFolder(), DesktopMcp({ server -> present && server == "xhs" }, query = { id, method, args, _ ->
            calls++
            assertEquals(server, id)
            assertEquals("search_feeds", method)
            assertEquals(setOf("keyword"),args.keySet())
            if (args.getString("keyword") == "offline") throw ToolProblem("unavailable","未连接")
            McpReply("露营笔记")
        }))
        fun voice() = plugins.assistantTools(AssistantToolExposure.LOCAL).registry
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
        present = false
        assertFalse(name in voice())
        assertTrue(catalog.enabled(listOf(name)).isEmpty())
        trace += "V02=Stopped"
        assertThrows(ToolProblem::class.java) { retained.execute(input) }
        assertEquals(3,calls)
        trace += "V04=Stopped"
        present = true
        assertTrue(name in voice())
        println("MCP_TRACE " + trace.joinToString(" "))
    }
    @Test fun keyedServiceIsOfferedOnlyWithStoredProtectedKey() {
        val rootDir = root.newFolder()
        val accounts = File(rootDir, "accounts")
        val catalog = JSONArray(javaClass.getResourceAsStream("/plugins/tool-catalog.json")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() })
        val items = (0 until catalog.length()).map { catalog.getJSONObject(it) }
        val echo = items.single { it.getString("id") == "mcp-demo" }.put("kind", "tool")
        val keyed = JSONObject()
            .put("id", "mcp-keyed")
            .put("kind", "tool")
            .put("name", "Keyed fixture")
            .put("mark", "K")
            .put("description", "Test-only service that needs a key")
            .put("tools", JSONArray().put("keyed_check"))
            .put("mcp", JSONObject().put("keyed_check", JSONObject()
                .put("method", "check").put("description", "Check the key")
                .put("inputs", JSONObject())))
            .put("mcpServer", JSONObject()
                .put("methods", JSONArray().put("check"))
                .put("key", JSONObject().put("header", "Authorization").put("format", "Bearer {key}"))
                .put("launch", JSONObject().put("type", "http").put("url", "http://127.0.0.1:1/mcp")))
        val entries = listOf(echo, keyed)
        val mcp = DesktopMcp({ true }, query = { _, _, _, _ -> McpReply("checked") },
            keys = McpKeyStore(accounts))
        mcp.configure(entries)
        val plugins = McpPlugins(mcp) { entries }
        fun names() = plugins.tools(CancelSignal(), false, { it }, { true }).map { it.spec.name }.toSet()

        val keyTrace = mutableListOf<String>()
        assertTrue("demo_echo" in names())
        println("KEY_TRACE_A K01=Offered")
        assertEquals("required", plugins.keyState(keyed))
        assertFalse("keyed tool must stay hidden without its key", "keyed_check" in names())
        keyTrace += "K02=Required"
        assertTrue(runCatching { plugins.key(JSONObject().put("id", "mcp-keyed")
            .put("action", "save").put("key", " ")) }.isFailure)

        plugins.key(JSONObject().put("id", "mcp-keyed").put("action", "save").put("key", "fixture-secret"))
        assertEquals("fixture-secret", File(accounts, "keyed/${McpKeyStore.FILE}").readText())
        assertEquals("configured", plugins.keyState(keyed))
        assertTrue("keyed_check" in names())
        val retained = plugins.tools(CancelSignal(), false, { it }, { true }).single { it.spec.name == "keyed_check" }
        assertEquals("checked", retained.execute("{}"))
        val config = McpPaths(File(rootDir, "install"), accounts, null).config(entries)
        val declaration = config.getJSONObject("servers").getJSONObject("keyed")
        assertEquals(File(accounts, "keyed/${McpKeyStore.FILE}").path,
            declaration.getJSONObject("key").getString("path"))
        assertFalse(declaration.toString().contains("fixture-secret"))
        keyTrace += "K03=Offered"

        plugins.key(JSONObject().put("id", "mcp-keyed").put("action", "clear"))
        assertEquals("required", plugins.keyState(keyed))
        assertFalse("keyed tool must disappear after deleting the key", "keyed_check" in names())
        assertEquals("not_configured", assertThrows(ToolProblem::class.java) { retained.execute("{}") }.code)
        assertFalse(File(accounts, "keyed/${McpKeyStore.FILE}").exists())
        keyTrace += "K04=Required"
        println("KEY_TRACE_B " + keyTrace.joinToString(" "))
    }

}
