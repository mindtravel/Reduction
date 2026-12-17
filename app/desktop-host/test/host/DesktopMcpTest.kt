package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolExposure
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.prompt.ModelText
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
        val grant = TicketGrant(groups=plugins.mcpGroups()).readOnly()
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
                .put("risk", "read").put("idempotent", true)
                .put("method", "check").put("description", "Check the key")
                .put("inputs", JSONObject())))
            .put("mcpServer", JSONObject()
                .put("methods", JSONArray().put("check"))
                .put("key", JSONObject().put("header", "Authorization").put("format", "Bearer {key}"))
                .put("launch", JSONObject().put("type", "http").put("url", "http://127.0.0.1:1/mcp")))
        val entries = listOf(echo, keyed)
        val mcp = DesktopMcp({ true }, query = { _, _, _, _ -> McpReply("checked") },
            home = File(rootDir, "install"), accountRoot = accounts)
        mcp.configure(entries)
        fun names() = mcp.tools(CancelSignal(), false, { it }, { true }).map { it.spec.name }.toSet()

        val keyTrace = mutableListOf<String>()
        assertTrue("demo_echo" in names())
        println("KEY_TRACE_A K01=Offered")
        assertEquals("required", mcp.keyState(keyed))
        assertFalse("keyed tool must stay hidden without its key", "keyed_check" in names())
        keyTrace += "K02=Required"
        assertTrue(runCatching { mcp.key(JSONObject().put("id", "mcp-keyed")
            .put("action", "save").put("key", " ")) }.isFailure)

        mcp.key(JSONObject().put("id", "mcp-keyed").put("action", "save").put("key", "fixture-secret"))
        assertEquals("fixture-secret", File(accounts, "keyed/${McpKeyStore.FILE}").readText())
        assertEquals("configured", mcp.keyState(keyed))
        assertTrue("keyed_check" in names())
        val retained = mcp.tools(CancelSignal(), false, { it }, { true }).single { it.spec.name == "keyed_check" }
        assertEquals("checked", retained.execute("{}"))
        val declaration = mcp.configuration.getJSONObject("servers").getJSONObject("keyed")
        assertEquals(File(accounts, "keyed/${McpKeyStore.FILE}").path,
            declaration.getJSONObject("key").getString("path"))
        assertFalse(declaration.toString().contains("fixture-secret"))
        keyTrace += "K03=Offered"

        mcp.key(JSONObject().put("id", "mcp-keyed").put("action", "clear"))
        assertEquals("required", mcp.keyState(keyed))
        assertFalse("keyed tool must disappear after deleting the key", "keyed_check" in names())
        assertEquals("not_configured", assertThrows(ToolProblem::class.java) { retained.execute("{}") }.code)
        assertFalse(File(accounts, "keyed/${McpKeyStore.FILE}").exists())
        keyTrace += "K04=Required"
        println("KEY_TRACE_B " + keyTrace.joinToString(" "))
    }

    private data class FakeMcp(val desktop: DesktopMcp, val events: File, val sessionPid: File, val childPid: File) {
        fun log(): List<JSONObject> = events.takeIf(File::isFile)?.readLines()?.filter(String::isNotBlank)
            ?.map(::JSONObject).orEmpty()
        fun pid(file: File): Long = file.readText().trim().toLong()
    }

    private fun tool(name: String, method: String, description: String = "", risk: String? = null,
                     idempotent: Boolean? = null): JSONObject {
        val item = JSONObject().put("method", method).put("description", description)
        if (risk != null) item.put("risk", risk)
        if (idempotent != null) item.put("idempotent", idempotent)
        return item
    }

    private fun fakeMcp(honorClose: Boolean = true, approvalTimeoutMillis: Long = 500,
                        queryTimeoutMillis: Long = 2000, closeTimeoutMillis: Long = 500,
                        approval: ((McpApprovalRequest, (McpApproval) -> Unit) -> Unit)? = null, consentScope: String? = null, mayCommit: Boolean = false, cleanupTool: String? = null, pluginUsage: String? = null, yieldsToUser: Boolean = false, timeouts: JSONObject? = null,
                        richParams: JSONObject? = null, observeAfter: JSONObject? = null,
                        direct: JSONObject? = null, straight: ((List<String>) -> JSONObject?)? = null,
                        words: ((List<String>) -> String?)? = null): FakeMcp {
        val dir = root.newFolder()
        val home = File(dir, "home").apply { mkdirs() }
        val accounts = File(dir, "accounts").apply { mkdirs() }
        val draft = File(dir, "draft").apply { mkdirs() }
        val events = File(dir, "events.log")
        val sessionPid = File(dir, "session.pid")
        val childPid = File(dir, "child.pid")
        val node = listOf("/usr/bin/node", "/usr/local/bin/node").map(::File).firstOrNull(File::isFile)
            ?: File(System.getenv("NODE") ?: "node")
        val script = """
import {appendFileSync, writeFileSync} from 'node:fs';
import {spawn} from 'node:child_process';
import {createInterface} from 'node:readline';
const log = __LOG__;
const sessionPidFile = __SESSION_PID__;
const childPidFile = __CHILD_PID__;
const honorClose = __HONOR_CLOSE__;
const tools = [
  {name:'read_note', inputSchema:{type:'object',properties:{note:{type:'string'}}}, annotations:{readOnlyHint:true, idempotentHint:true}},
  {name:'write_note', inputSchema:{type:'object',properties:{note:{type:'string'}}}, annotations:{readOnlyHint:false, destructiveHint:false, idempotentHint:false}},
  {name:'delete_note', inputSchema:{type:'object',properties:{note:{type:'string'}}}, annotations:{destructiveHint:true}},
  {name:'bare_tool', inputSchema:{type:'object',properties:{note:{type:'string'}}}},
  {name:'slow', inputSchema:{type:'object',properties:{note:{type:'string'}}}, annotations:{readOnlyHint:true}},
  {name:'rich_tool', inputSchema:{type:'object', additionalProperties:false, properties:{flag:{type:'boolean'}, amount:{type:'number'}, tags:{type:'array', items:{type:'string'}}, target:{type:'object', additionalProperties:false, properties:{name:{type:'string'}, count:{type:'integer'}}, required:['name']}, mode:{type:'string', enum:['one','two']}, hint:{type:'string', description:'service words'}, extra:{type:'string', description:'rarely used'}}, required:['flag','amount','tags','target','mode']}, annotations:{readOnlyHint:true, idempotentHint:true}}
];
function record(value) { appendFileSync(log, JSON.stringify(value) + '\n'); }
function write(value) { process.stdout.write(JSON.stringify(value) + '\n'); }
function oneShot() {
  let raw = '';
  process.stdin.setEncoding('utf8');
  process.stdin.on('data', chunk => raw += chunk);
  process.stdin.on('end', () => {
    let document;
    try { document = JSON.parse(raw); } catch { write({ok:false, code:'invalid_request'}); process.exitCode = 1; return; }
    const request = document.request || {};
    if (request.action === 'list') {
      if (!document.config?.servers?.[request.server]) { write({ok:false, code:'M03'}); process.exitCode = 1; return; }
      record({kind:'list', server:request.server});
      write({ok:true, tools});
      return;
    }
    write({ok:true, events:['M01','M02'], text:'one-shot', pictures:[]});
  });
}
function session() {
  const child = spawn(process.execPath, ['-e', 'setInterval(()=>{},1000)'], {stdio:'ignore'});
  writeFileSync(sessionPidFile, String(process.pid));
  writeFileSync(childPidFile, String(child.pid));
  record({kind:'open', pid:process.pid, child:child.pid});
  let calls = 0, closing = false;
  const shutdown = () => {
    if (closing) return;
    closing = true;
    try { child.kill('SIGTERM'); } catch {}
    setTimeout(() => { record({kind:'close', pid:process.pid, child:child.pid}); process.exit(0); }, 20);
  };
  const input = createInterface({input:process.stdin});
  input.on('line', line => {
    let document;
    try { document = JSON.parse(line); } catch { write({ok:false, code:'invalid_request'}); return; }
    const id = document.id, request = document.request || {};
    if (request.action === 'close') { if (honorClose) shutdown(); return; }
    if (request.action === 'tools') { write({id, ok:true, tools}); return; }
    if (request.action === 'query') {
      if (request.method === 'slow') return;
      calls++;
      record({kind:'query', method:request.method, arguments:request.arguments, pid:process.pid, child:child.pid, calls});
      if (request.method === 'rich_tool' && request.arguments?.target?.name === 'explode') {
        write({id, ok:false, code:'M05'});
        return;
      }
      if (request.method === 'rich_tool' && request.arguments?.target?.name === 'refused') {
        write({id, ok:false, code:'M05', detail:'target window is not in the foreground'});
        return;
      }
      if (request.method === 'rich_tool' && request.arguments?.target?.name === 'stalled') {
        write({id, ok:false, code:'M05', detail:'timeout'});
        return;
      }
      const reply = {id, ok:true, events:['M01','M02'], text:'done:' + request.method + ':' + JSON.stringify(request.arguments || {}) + ':' + child.pid + ':' + calls, pictures:[]};
      if (request.arguments?.note === 'long batch') setTimeout(() => write(reply), 700); else write(reply);
      return;
    }
    write({id, ok:false, code:'invalid_request'});
  });
  input.on('close', () => { if (honorClose) shutdown(); });
}
if (process.argv.includes('--session')) session(); else oneShot();
""".trimStart()
            .replace("__LOG__", JSONObject.quote(events.path))
            .replace("__SESSION_PID__", JSONObject.quote(sessionPid.path))
            .replace("__CHILD_PID__", JSONObject.quote(childPid.path))
            .replace("__HONOR_CLOSE__", honorClose.toString())
        File(home, "mcp.mjs").writeText(script)
        val plugin = JSONObject()
            .put("id", "mcp-fake").put("kind", "tool").put("name", "Fake").put("mark", "F")
            .put("description", "fake mcp service")
            .apply { if (pluginUsage != null) put("usage", pluginUsage) }
            .put("tools", JSONArray().put("read_note").put("write_note").put("delete_note").put("bare_tool")
                .put("read_override").put("slow_tool").put("rich_tool"))
            .put("mcp", JSONObject()
                .put("read_note", tool("read_note", "read_note", "读取内容"))
                .put("write_note", tool("write_note", "write_note", "写入内容").apply { if (mayCommit) put("mayCommit", true) })
                .put("delete_note", tool("delete_note", "delete_note", "删除内容"))
                .put("bare_tool", tool("bare_tool", "bare_tool", "没有声明"))
                .put("read_override", tool("read_override", "write_note", "清单覆盖为只读", "read", true))
                .put("slow_tool", tool("slow_tool", "slow", "不会回应"))
                .put("rich_tool", tool("rich_tool", "rich_tool", "完整参数", "read", true).apply { if (richParams != null) put("params", richParams) }))
            .put("mcpServer", JSONObject()
                .put("methods", JSONArray().put("read_note").put("write_note").put("delete_note").put("bare_tool").put("slow").put("rich_tool"))
                .put("defaults", JSONObject())
                .put("launch", JSONObject().put("type", "http").put("url", "http://127.0.0.1:1/mcp"))
                .apply {
                    if (consentScope != null) put("consentScope", consentScope)
                    if (cleanupTool != null) put("cleanupTool", cleanupTool)
                    if (yieldsToUser) put("yieldsToUser", true)
                    if (observeAfter != null) put("observeAfter", observeAfter)
                    if (direct != null) put("direct", direct)
                    if (timeouts != null) put("timeouts", timeouts)
                })
        val desktop = DesktopMcp({ true }, home = home, accountRoot = accounts, node = node, draft = draft, direct = straight, words = words,
            approval = approval, approvalTimeoutMillis = approvalTimeoutMillis,
            queryTimeoutMillis = queryTimeoutMillis, closeTimeoutMillis = closeTimeoutMillis)
        desktop.configure(listOf(plugin))
        return FakeMcp(desktop, events, sessionPid, childPid)
    }

    private fun alive(pid: Long): Boolean = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    @Test fun mcpSchemasPassThroughAndAreValidatedAsDeclared() {
        val fake = fakeMcp()
        val mcp = fake.desktop
        val signal = CancelSignal()
        val tools = mcp.tools(signal, true, { it }, { true }).associateBy { it.spec.name }
        val rich = tools.getValue("rich_tool")
        val expected = JSONObject("""
            {"type":"object","additionalProperties":false,"properties":{
              "flag":{"type":"boolean"},"amount":{"type":"number"},
              "tags":{"type":"array","items":{"type":"string"}},
              "target":{"type":"object","additionalProperties":false,
                "properties":{"name":{"type":"string"},"count":{"type":"integer"}},"required":["name"]},
              "mode":{"type":"string","enum":["one","two"]},
              "hint":{"type":"string","description":"service words"},"extra":{"type":"string","description":"rarely used"}},
             "required":["flag","amount","tags","target","mode"]}
        """.trim())
        val declared = rich.spec.toJson().getJSONObject("function").getJSONObject("parameters")
        assertTrue("model must see the service inputSchema unchanged", declared.similar(expected))
        println("MCP_SCHEMA_TRACE success S01=Declared S02=Called S04=Returned")
        val valid = """{"flag":true,"amount":1.5,"tags":["a","b"],"target":{"name":"ok","count":2},"mode":"one"}"""
        val result = rich.execute(valid)
        assertTrue(result.startsWith("done:rich_tool:"))
        val arguments = fake.log().last { it.optString("kind") == "query" }.getJSONObject("arguments")
        assertTrue("valid values reach the service unchanged", arguments.similar(JSONObject(valid)))

        val queries = fake.log().count { it.optString("kind") == "query" }
        for (invalid in listOf(
            """{"flag":true,"tags":["a"],"target":{"name":"ok","count":1},"mode":"one"}""",
            """{"flag":"yes","amount":1.5,"tags":["a"],"target":{"name":"ok"},"mode":"one"}""",
            """{"flag":true,"amount":1.5,"tags":["a"],"target":{"name":"ok"},"mode":"three"}""")) {
            assertThrows(Exception::class.java) { rich.execute(invalid) }
        }
        assertEquals("invalid arguments must not reach the service", queries, fake.log().count { it.optString("kind") == "query" })
        println("MCP_SCHEMA_TRACE invalid S01=Declared S03=Rejected")

        val failed = """{"flag":true,"amount":2,"tags":[],"target":{"name":"explode"},"mode":"two"}"""
        assertEquals("unavailable", assertThrows(ToolProblem::class.java) { rich.execute(failed) }.code)
        val refused = assertThrows(ToolProblem::class.java) {
            rich.execute("""{"flag":true,"amount":2,"tags":[],"target":{"name":"refused"},"mode":"two"}""") }
        assertEquals("unavailable", refused.code)
        assertTrue("the tool's own reason reaches the model: ${refused.message}",
            refused.message.orEmpty().contains("target window is not in the foreground"))
        val executed = com.mindtravel.reduction.runtime.tool.registry.ToolRegistry(listOf(rich))
            .executeWithOutcome("rich_tool", """{"flag":true,"amount":2,"tags":[],"target":{"name":"refused"},"mode":"two"}""")
        assertEquals("unavailable", executed.errorCode)
        assertTrue(executed.text, executed.text.startsWith(ModelText.text("runtime/tool/failure/prefix")))
        assertTrue(executed.text, executed.text.contains("target window is not in the foreground"))
        assertFalse("the service did not say whether it acted, so the result does not guess", executed.text.removePrefix(ModelText.text("runtime/tool/failure/prefix")).contains("执行"))
        val stalled = assertThrows(ToolProblem::class.java) {
            rich.execute("""{"flag":true,"amount":2,"tags":[],"target":{"name":"stalled"},"mode":"two"}""") }
        assertTrue("a timeout is named as one: ${stalled.message}", stalled.message.orEmpty().contains("限定时间"))
        println("MCP_SCHEMA_TRACE failure S01=Declared S02=Called S05=Failed")
        mcp.closeTask(signal)
    }

    @Test fun theStopKeyHaltsDesktopActionsUntilThePersonSpeaksAgain() {
        val fake = fakeMcp(yieldsToUser = true, approval = { _, callback -> callback(McpApproval.ALLOW_TASK) })
        val mcp = fake.desktop
        val signal = CancelSignal()
        val tools = mcp.tools(signal, true, { it }, { true }).associateBy { it.spec.name }
        assertFalse("nothing is acting before the first action", mcp.desktopActing())
        assertFalse("the key stops nothing when nothing is acting", mcp.stopDesktop())
        assertTrue(tools.getValue("write_note").execute("""{"note":"one"}""").startsWith("done:write_note"))
        assertTrue("an action that yields to the person shows the stop key", mcp.desktopActing())

        assertTrue(mcp.stopDesktop())
        assertFalse(mcp.desktopActing())
        val before = fake.log().count { it.optString("kind") == "query" }
        val stopped = assertThrows(ToolProblem::class.java) { tools.getValue("write_note").execute("""{"note":"two"}""") }
        assertEquals("denied", stopped.code)
        assertTrue(stopped.message.orEmpty(), stopped.message.orEmpty().contains("停止"))
        assertEquals("a stopped action never reaches the service", before, fake.log().count { it.optString("kind") == "query" })
        assertTrue("reading stays possible while stopped", tools.getValue("read_note").execute("""{"note":"look"}""").startsWith("done:read_note"))

        mcp.localTurn()
        assertTrue(tools.getValue("write_note").execute("""{"note":"three"}""").startsWith("done:write_note"))
        mcp.closeTask(signal)
    }

    @Test fun aToolThatDeclaresALongerRunIsWaitedForThatLong() {
        val short = fakeMcp(queryTimeoutMillis = 250)
        val shortSignal = CancelSignal()
        val shortTools = short.desktop.tools(shortSignal, true, { it }, { true }).associateBy { it.spec.name }
        assertEquals("without a declaration the ordinary wait applies", "unavailable",
            assertThrows(ToolProblem::class.java) { shortTools.getValue("read_note").execute("""{"note":"long batch"}""") }.code)
        short.desktop.closeTask(shortSignal)

        val long = fakeMcp(queryTimeoutMillis = 250, timeouts = JSONObject().put("read_note", 2))
        val longSignal = CancelSignal()
        val longTools = long.desktop.tools(longSignal, true, { it }, { true }).associateBy { it.spec.name }
        assertTrue(longTools.getValue("read_note").execute("""{"note":"long batch"}""").startsWith("done:read_note"))
        long.desktop.closeTask(longSignal)
    }

    @Test fun anActionBringsBackWhatTheTargetLooksLikeAfterwards() {
        val rule = JSONObject().put("method", "read_note").put("require", JSONArray().put("note"))
            .put("carry", JSONArray().put("note")).put("unless", JSONArray().put("quiet"))
            .put("own", JSONObject().put("bare_tool", JSONObject().put("quiet", true)))
        val fake = fakeMcp(yieldsToUser = true, observeAfter = rule, approval = { _, callback -> callback(McpApproval.ALLOW_TASK) })
        val mcp = fake.desktop
        val signal = CancelSignal()
        val tools = mcp.tools(signal, true, { it }, { true }).associateBy { it.spec.name }
        fun queries() = fake.log().filter { it.optString("kind") == "query" }.map { it.optString("method") }
        val acted = tools.getValue("write_note").execute("""{"note":"one"}""")
        assertTrue(acted, acted.startsWith("done:write_note") && acted.contains(DesktopMcp.OBSERVED_AFTER) && acted.contains("done:read_note"))
        assertEquals(listOf("write_note", "read_note"), queries().takeLast(2))
        assertEquals("one", fake.log().last { it.optString("kind") == "query" }.getJSONObject("arguments").getString("note"))
        val asked = tools.getValue("write_note").execute("""{"note":"two","quiet":true}""")
        assertFalse("a call that asks for its own observation is not observed twice", asked.contains(DesktopMcp.OBSERVED_AFTER))
        assertEquals("write_note", queries().last())
        val own = tools.getValue("bare_tool").execute("""{"note":"three"}""")
        assertFalse("a tool that observes by itself is not read after", own.contains(DesktopMcp.OBSERVED_AFTER))
        assertEquals("bare_tool", queries().last())
        assertTrue("and is asked to observe", fake.log().last { it.optString("kind") == "query" }.getJSONObject("arguments").getBoolean("quiet"))
        val read = tools.getValue("read_note").execute("""{"note":"one"}""")
        assertFalse("a read is not followed by another read", read.contains(DesktopMcp.OBSERVED_AFTER))
        mcp.closeTask(signal)
    }

    @Test fun inputThatWouldTakeThePersonsKeysGoesStraightToTheWindowFirst() {
        val rule = JSONObject().put("when", JSONObject().put("mode", "front")).put("window", "note")
            .put("methods", JSONObject().put("write_note", JSONObject().put("action", "text")
                .put("pass", JSONArray().put("words")).put("placed", JSONArray().put("x")).put("unless", JSONArray().put("element"))))
            .put("frame", JSONObject().put("window", "note").put("scale", "shrunk").put("bounds", "sat"))
            .put("batch", JSONObject().put("method", "bare_tool").put("steps", "steps").put("tool", "tool").put("arguments", "args").put("delay", "wait"))
        val sent = mutableListOf<List<String>>()
        var changed = 0.5
        var reachable = true
        val fake = fakeMcp(yieldsToUser = true, direct = rule, observeAfter = JSONObject().put("method", "read_note")
            .put("require", JSONArray().put("note")).put("carry", JSONArray().put("note")).put("unless", JSONArray().put("steps")),
            straight = { arguments -> sent += arguments; if (reachable) JSONObject().put("delivered", true).put("changed", changed) else null },
            approval = { _, callback -> callback(McpApproval.ALLOW_TASK) })
        val mcp = fake.desktop
        val signal = CancelSignal()
        val tools = mcp.tools(signal, true, { it }, { true }).associateBy { it.spec.name }
        fun queries() = fake.log().filter { it.optString("kind") == "query" }.map { it.optString("method") }
        fun text(value: String) = java.util.Base64.getEncoder().encodeToString(value.toByteArray())

        val plain = tools.getValue("write_note").execute("""{"note":"7","words":"你好"}""")
        assertTrue("a call that does not ask for the person's keys goes to the service", plain.startsWith("done:write_note") && sent.isEmpty())

        val straight = tools.getValue("write_note").execute("""{"note":"7","words":"你好","mode":"front"}""")
        assertTrue(straight, straight.startsWith(DesktopMcp.SENT_STRAIGHT) && straight.contains("done:read_note"))
        assertEquals(listOf("--deliver", "text", "--window", text("7"), "--words", text("你好")), sent.single())
        assertEquals("the service only showed the window afterwards", listOf("write_note", "read_note", "read_note"), queries())

        assertTrue("a kind of target the window cannot be handed stays with the service",
            tools.getValue("write_note").execute("""{"note":"7","words":"x","mode":"front","element":"e1"}""").startsWith("done:write_note"))
        assertEquals(1, sent.size)

        changed = 0.0
        val unchanged = tools.getValue("write_note").execute("""{"note":"7","words":"再来","mode":"front"}""")
        assertTrue(unchanged, unchanged.startsWith(DesktopMcp.SENT_STRAIGHT + DesktopMcp.STRAIGHT_UNCHANGED))
        assertEquals(2, sent.size)
        val again = tools.getValue("write_note").execute("""{"note":"7","words":"再来","mode":"front"}""")
        assertTrue("asked again after nothing changed, the service does it its way", again.startsWith("done:write_note"))
        assertEquals("and the window is not sent the same thing twice", 2, sent.size)

        changed = 0.3
        val batch = tools.getValue("bare_tool").execute(
            """{"note":"7","mode":"front","wait":0,"steps":[{"tool":"write_note","args":{"words":"a"}},{"tool":"write_note","args":{"words":"b"}}]}""")
        assertTrue(batch, batch.startsWith(DesktopMcp.SENT_STRAIGHT) && batch.contains("done:read_note"))
        assertEquals(listOf(text("a"), text("b")), sent.takeLast(2).map { it.last() })
        val mixed = tools.getValue("bare_tool").execute(
            """{"note":"7","mode":"front","steps":[{"tool":"write_note","args":{"words":"a"}},{"tool":"other","args":{}}]}""")
        assertTrue("a batch with a step the window cannot be handed stays whole with the service", mixed.startsWith("done:bare_tool"))
        assertEquals(4, sent.size)

        val unplaced = tools.getValue("write_note").execute("""{"note":"9","words":"x","x":40,"mode":"front"}""")
        assertTrue("a place in a picture the service never described stays with the service", unplaced.startsWith("done:write_note"))
        assertEquals(4, sent.size)

        reachable = false
        assertTrue("without the helper the service does it", tools.getValue("write_note").execute("""{"note":"7","words":"x","mode":"front"}""").startsWith("done:write_note"))
        mcp.closeTask(signal)
    }

    @Test fun aWindowThatDescribesNoControlsIsGivenAsItsWordsAndWhereTheyAre() {
        val rule = JSONObject().put("when", JSONObject().put("mode", "front")).put("window", "pane")
            .put("methods", JSONObject().put("write_note", JSONObject().put("action", "scroll").put("pass", JSONArray().put("way"))))
            .put("batch", JSONObject().put("method", "bare_tool").put("steps", "steps").put("tool", "tool").put("arguments", "args").put("delay", "wait"))
            .put("frame", JSONObject().put("window", "pane").put("scale", "shrunk").put("bounds", "sat").put("controls", "controls").put("picture", "picture"))
        var screen = 0
        val read = mutableListOf<List<String>>()
        val sent = mutableListOf<List<String>>()
        val fake = fakeMcp(yieldsToUser = true, direct = rule,
            straight = { arguments -> sent += arguments; screen++; JSONObject().put("delivered", true).put("changed", 0.4) },
            words = { arguments -> read += arguments; "10 20 第${screen}屏\n30 40 一直都在" },
            approval = { _, callback -> callback(McpApproval.ALLOW_TASK) })
        val mcp = fake.desktop
        val signal = CancelSignal()
        val tools = mcp.tools(signal, true, { it }, { true }).associateBy { it.spec.name }
        fun text(value: String) = java.util.Base64.getEncoder().encodeToString(value.toByteArray())

        // The fake service echoes its arguments, so the call itself carries what a real one would report.
        val described = """"pane":7,"shrunk":0.5,"sat":{"x":100,"y":50},"controls":0"""
        val bare = tools.getValue("read_note").execute("{$described}")
        assertTrue(bare, bare.contains(DesktopMcp.WORDS_SHOWN) && bare.contains("10 20 第0屏"))
        assertEquals(listOf("--read", "--window", text("7"), "--scale", text("0.5"), "--left", text("100"), "--top", text("50")), read.single())

        val described2 = """"pane":8,"shrunk":1,"sat":{"x":0,"y":0},"controls":12"""
        assertFalse("a window that describes its controls is left as the service gave it",
            tools.getValue("read_note").execute("{$described2}").contains(DesktopMcp.WORDS_SHOWN))
        assertEquals(1, read.size)

        // Such a window is handed its input straight without being asked to, and a batch brings back what passed by.
        val batch = tools.getValue("bare_tool").execute(
            """{"pane":7,"wait":0,"steps":[{"tool":"write_note","args":{"way":"up"}},{"tool":"write_note","args":{"way":"up"}},{"tool":"write_note","args":{"way":"up"}}]}""")
        assertTrue(batch, batch.startsWith(DesktopMcp.SENT_STRAIGHT) && batch.contains(DesktopMcp.WORDS_PASSED))
        assertEquals(3, sent.size)
        assertEquals("each line that stayed on screen is told once", 1, Regex("一直都在").findAll(batch.substringAfter(DesktopMcp.WORDS_PASSED)).count())
        assertTrue(batch, batch.contains("第1屏") && batch.contains("第2屏"))
        mcp.closeTask(signal)
    }

    @Test fun workThePersonCanWatchAndStopIsOnlyAskedAboutWhenItCommits() {
        val asked = mutableListOf<McpApprovalRequest>()
        val fake = fakeMcp(yieldsToUser = true, mayCommit = true, approval = { request, callback -> asked += request; callback(McpApproval.ALLOW) })
        val mcp = fake.desktop
        val signal = CancelSignal()
        val tools = mcp.tools(signal, true, { it }, { true }).associateBy { it.spec.name }
        assertTrue(tools.getValue("write_note").execute("""{"note":"one","commits":false}""").startsWith("done:write_note"))
        assertTrue("opening, pointing and typing are not asked about: $asked", asked.isEmpty())
        assertTrue(tools.getValue("write_note").execute("""{"note":"two","commits":true}""").startsWith("done:write_note"))
        assertEquals("the call the model says sends or saves is", 1, asked.size)
        assertTrue(asked.single().commits)
        mcp.closeTask(signal)
    }

    @Test fun aServiceThatDoesNotYieldIsNotStoppedByTheKey() {
        val fake = fakeMcp(approval = { _, callback -> callback(McpApproval.ALLOW_TASK) })
        val mcp = fake.desktop
        val signal = CancelSignal()
        val tools = mcp.tools(signal, true, { it }, { true }).associateBy { it.spec.name }
        assertTrue(tools.getValue("write_note").execute("""{"note":"one"}""").startsWith("done:write_note"))
        assertFalse(mcp.desktopActing())
        assertFalse(mcp.stopDesktop())
        assertTrue(tools.getValue("write_note").execute("""{"note":"two"}""").startsWith("done:write_note"))
        mcp.closeTask(signal)
    }

    @Test fun mcpSideEffectDeclarationsDriveConfirmationAndInvalidation() {
        var allow = false
        var asks = 0
        var title = ""
        var message = ""
        val fake = fakeMcp(approval = { request, callback ->
            asks++
            title = request.title
            message = request.message
            callback(if (allow) McpApproval.ALLOW else McpApproval.DENY)
        })
        val mcp = fake.desktop
        val signal = CancelSignal()
        val tools = mcp.tools(signal, true, { it }, { true }).associateBy { it.spec.name }
        assertEquals(com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk.READ, tools.getValue("read_note").metadata.risk)
        assertTrue(tools.getValue("read_note").metadata.idempotent)
        assertEquals(com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk.MUTATE, tools.getValue("write_note").metadata.risk)
        assertFalse(tools.getValue("write_note").metadata.idempotent)
        assertEquals(com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk.IRREVERSIBLE, tools.getValue("delete_note").metadata.risk)
        assertEquals(com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk.MUTATE, tools.getValue("bare_tool").metadata.risk)
        assertEquals(com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk.READ, tools.getValue("read_override").metadata.risk)
        assertTrue(tools.getValue("read_override").metadata.idempotent)

        assertTrue(tools.getValue("read_note").execute("""{"note":"hello"}""").startsWith("done:read_note"))
        assertEquals(0, asks)
        println("MCP_CAP_TRACE confirm read C01=ReadRunning C02=Returned")

        val denied = assertThrows(ToolProblem::class.java) { tools.getValue("write_note").execute("""{"note":"secret note"}""") }
        assertEquals("denied", denied.code)
        assertEquals(1, asks)
        assertTrue(title, title.contains("修改"))
        assertTrue(message, message.contains("write_note") && message.contains("secret note") && message.contains("fake"))
        assertEquals(1, fake.log().count { it.optString("kind") == "query" })
        println("MCP_CAP_TRACE confirm deny C03=Confirming C06=Denied")

        assertThrows(ToolProblem::class.java) { tools.getValue("bare_tool").execute("""{"note":"undeclared"}""") }
        assertEquals(2, asks)
        assertEquals(1, fake.log().count { it.optString("kind") == "query" })

        allow = true
        assertTrue(tools.getValue("write_note").execute("""{"note":"hello"}""").startsWith("done:write_note"))
        assertEquals(2, fake.log().count { it.optString("kind") == "query" })
        println("MCP_CAP_TRACE confirm approve C03=Confirming C04=Mutating C05=Returned")

        allow = false
        val asksBeforeOverride = asks
        assertTrue(tools.getValue("read_override").execute("""{"note":"override"}""").startsWith("done:write_note"))
        assertEquals(asksBeforeOverride, asks)
        assertEquals(3, fake.log().count { it.optString("kind") == "query" })

        var late: ((McpApproval) -> Unit)? = null
        val expiring = fakeMcp(approvalTimeoutMillis = 80, approval = { _, callback -> late = callback })
        val expiringSignal = CancelSignal()
        val expiringTools = expiring.desktop.tools(expiringSignal, true, { it }, { true }).associateBy { it.spec.name }
        expiringTools.getValue("read_note").execute("""{"note":"keep"}""")
        val queriesBeforeExpiry = expiring.log().count { it.optString("kind") == "query" }
        val expired = assertThrows(ToolProblem::class.java) { expiringTools.getValue("write_note").execute("""{"note":"late"}""") }
        assertEquals("expired", expired.code)
        late?.invoke(McpApproval.ALLOW)
        assertEquals(queriesBeforeExpiry, expiring.log().count { it.optString("kind") == "query" })
        println("MCP_CAP_TRACE confirm expire C03=Confirming C07=Expired")

        var permitted = true
        val changing = fakeMcp(approval = { _, callback -> permitted = false; callback(McpApproval.ALLOW) })
        val changingSignal = CancelSignal()
        val changingTools = changing.desktop.tools(changingSignal, true, { it }, { permitted }).associateBy { it.spec.name }
        changingTools.getValue("read_note").execute("""{"note":"open"}""")
        val changingSessionPid = changing.pid(changing.sessionPid)
        val changingChildPid = changing.pid(changing.childPid)
        assertEquals("permission", assertThrows(ToolProblem::class.java) { changingTools.getValue("write_note").execute("""{"note":"changed"}""") }.code)
        assertEquals(1, changing.log().count { it.optString("kind") == "query" })
        val changedReceipt = changing.desktop.closeTask(changingSignal).getJSONArray("closed").getJSONObject(0)
        assertTrue(changedReceipt.getBoolean("treeExited"))
        assertFalse(alive(changingSessionPid))
        assertFalse(alive(changingChildPid))
        println("MCP_CAP_TRACE confirm changed C03=Confirming C07=Expired")

        val closed = mcp.closeTask(signal)
        assertTrue(closed.getJSONArray("closed").length() >= 1)
        assertTrue(expiring.desktop.closeTask(expiringSignal).getJSONArray("closed").length() >= 1)
    }

    @Test fun mcpConsentRemembersScopeAndForgetsItAtTaskEnd() {
        var asks = 0
        var message = ""
        val allow = fakeMcp(consentScope = "note", approval = { request, callback -> asks++; message = request.message; callback(McpApproval.ALLOW) })
        val signal = CancelSignal()
        val tools = allow.desktop.tools(signal, true, { it }, { true }).associateBy { it.spec.name }
        fun write(scope: String) = tools.getValue("write_note").execute(JSONObject().put("note", scope).toString())
        write("alpha")
        assertEquals(1, asks)
        write("alpha")
        assertEquals("same scope does not ask again", 1, asks)
        write("beta")
        assertEquals("changed scope asks again", 2, asks)
        assertTrue("change message names the new scope", message.contains("范围已变化") && message.contains("beta") && message.contains("alpha"))
        write("beta")
        assertEquals(2, asks)
        assertTrue(allow.log().any { it.optString("method") == "write_note" && it.getJSONObject("arguments").getString("note") == "beta" })
        allow.desktop.closeTask(signal)
        println("MCP_CONSENT_TRACE scope G01=Idle G03=Confirm G05=Idle G02=Execute G09=Idle G03=Confirm G05=Idle G02=Execute G09=Idle G11=Cleared")
        val next = fakeMcp(consentScope = "note", approval = { _, callback -> asks++; callback(McpApproval.ALLOW) })
        val nextSignal = CancelSignal()
        val nextTool = next.desktop.tools(nextSignal, true, { it }, { true }).single { it.spec.name == "write_note" }
        val asksBefore = asks
        nextTool.execute("""{"note":"alpha"}""")
        assertEquals("a new task asks for the same scope again", asksBefore + 1, asks)
        next.desktop.closeTask(nextSignal)
        println("MCP_CONSENT_TRACE reset G01=Idle G03=Confirm G05=Idle G11=Cleared")

        var wideAsks = 0
        var wideTitle = ""
        var wideMessage = ""
        val wide = fakeMcp(consentScope = "note", approval = { request, callback ->
            wideAsks++; wideTitle = request.title; wideMessage = request.message
            callback(if (wideAsks == 1) McpApproval.ALLOW_TASK else McpApproval.ALLOW)
        })
        val wideSignal = CancelSignal()
        val wideTools = wide.desktop.tools(wideSignal, true, { it }, { true }).associateBy { it.spec.name }
        wideTools.getValue("write_note").execute("""{"note":"alpha"}""")
        assertEquals(1, wideAsks)
        val titleBefore = wideTitle
        wideTools.getValue("write_note").execute("""{"note":"beta"}""")
        assertEquals("do not ask me lifts asking again on a changed scope", 1, wideAsks)
        assertEquals(titleBefore, wideTitle)
        wideTools.getValue("delete_note").execute("""{"note":"beta"}""")
        assertEquals("irreversible calls still ask after do not ask me", 2, wideAsks)
        assertTrue(wideTitle.contains("不可逆"))
        assertTrue(wideMessage.contains("delete_note") && wideMessage.contains("beta"))
        wideTools.getValue("delete_note").execute("""{"note":"beta"}""")
        assertEquals("irreversible calls ask every time", 3, wideAsks)
        wide.desktop.closeTask(wideSignal)
        println("MCP_CONSENT_TRACE taskwide G01=Idle G03=Confirm G05=Idle G10=Execute G09=Idle G04=Irreversible G07=Idle G04=Irreversible G07=Idle G11=Cleared")

        val denied = fakeMcp(consentScope = "note", approval = { _, callback -> callback(McpApproval.DENY) })
        val deniedSignal = CancelSignal()
        val deniedTools = denied.desktop.tools(deniedSignal, true, { it }, { true }).associateBy { it.spec.name }
        assertEquals("denied", assertThrows(ToolProblem::class.java) { deniedTools.getValue("write_note").execute("""{"note":"alpha"}""") }.code)
        assertEquals(0, denied.log().count { it.optString("kind") == "query" })
        denied.desktop.closeTask(deniedSignal)
        println("MCP_CONSENT_TRACE denied G01=Idle G03=Confirm G06=Denied")

        val irreversible = fakeMcp(approval = { _, callback -> callback(McpApproval.DENY) })
        val irreversibleSignal = CancelSignal()
        val irreversibleTool = irreversible.desktop.tools(irreversibleSignal, true, { it }, { true }).single { it.spec.name == "delete_note" }
        assertEquals("denied", assertThrows(ToolProblem::class.java) { irreversibleTool.execute("""{"note":"alpha"}""") }.code)
        irreversible.desktop.closeTask(irreversibleSignal)
        println("MCP_CONSENT_TRACE irreversibleDenied G01=Idle G04=Irreversible G08=Denied")
    }

    @Test fun mcpToolUsageAndGenericParameterDescriptionsReachTheModel() {
        val usage = "使用须知：\n- 插件自己的使用说明，只随第一个工具的说明发一次。"
        val fake = fakeMcp(consentScope = "note", mayCommit = true, pluginUsage = usage)
        val mcp = fake.desktop
        val signal = CancelSignal()
        val tools = mcp.tools(signal, true, { it }, { true }).associateBy { it.spec.name }
        assertEquals("the plugin usage is sent once, not once per tool", 1, tools.values.count { it.spec.description.contains(usage) })
        assertTrue("the first tool carries the plugin usage verbatim", mcp.tools(signal, true, { it }, { true }).first().spec.description.endsWith("\n" + usage))
        val write = tools.getValue("write_note").spec.toJson().getJSONObject("function").getJSONObject("parameters")
        val note = write.getJSONObject("properties").getJSONObject("note").getString("description")
        assertTrue(note.contains("同意范围"))
        assertTrue(note.contains("重新确认"))
        assertTrue(note.contains(DesktopMcp.CONSENT_SCOPE_DESCRIPTION))
        val read = tools.getValue("read_note").spec.toJson().getJSONObject("function").getJSONObject("parameters")
        assertEquals("read tools do not ask for a consent scope", null, read.optJSONObject("properties")?.optJSONObject("note")?.opt("description"))
        val commits = write.getJSONObject("properties").getJSONObject("commits").getString("description")
        assertEquals(DesktopMcp.COMMITS_DESCRIPTION, commits)
        for (word in listOf("发送", "保存", "删除", "关闭")) assertTrue("missing $word in $commits", commits.contains(word))
        for (generic in listOf(DesktopMcp.CONSENT_SCOPE_DESCRIPTION, DesktopMcp.COMMITS_DESCRIPTION)) {
            assertFalse("generic text must not name the plugin: $generic", generic.contains("Cua"))
        }
        mcp.closeTask(signal)
        println("MCP_USAGE_TRACE plugin usage and parameter descriptions reach model declarations")
    }

    @Test fun mcpMayCommitAddsRequiredDeclarationAndIrreversibleConfirmation() {
        var asks = 0
        var title = ""
        var message = ""
        var first = true
        var decision = McpApproval.ALLOW
        val fake = fakeMcp(consentScope = "note", mayCommit = true, approval = { request, callback ->
            asks++; title = request.title; message = request.message
            val choice = if (first) McpApproval.ALLOW_TASK.also { first = false } else decision
            callback(choice)
        })
        val mcp = fake.desktop
        val signal = CancelSignal()
        val tool = mcp.tools(signal, true, { it }, { true }).single { it.spec.name == "write_note" }
        val schema = tool.spec.toJson().getJSONObject("function").getJSONObject("parameters")
        val commits = schema.getJSONObject("properties").getJSONObject("commits")
        assertEquals("boolean", commits.getString("type"))
        assertTrue(schema.getJSONArray("required").toList().contains("commits"))
        val description = commits.getString("description")
        for (word in listOf("发送", "保存", "删除", "关闭")) assertTrue("missing $word in $description", description.contains(word))

        val queriesBefore = fake.log().count { it.optString("kind") == "query" }
        assertThrows(Exception::class.java) { tool.execute("""{"note":"alpha"}""") }
        assertThrows(Exception::class.java) { tool.execute("""{"note":"alpha","commits":"yes"}""") }
        assertEquals(queriesBefore, fake.log().count { it.optString("kind") == "query" })
        println("MCP_COMMIT_TRACE rejected T03=Denied")

        assertTrue(tool.execute("""{"note":"alpha","commits":false}""").startsWith("done:write_note"))
        assertEquals(1, asks)
        assertTrue(title.contains("修改"))
        val sent = fake.log().last { it.optString("kind") == "query" }.getJSONObject("arguments")
        assertEquals(setOf("note"), sent.keySet())
        assertEquals("alpha", sent.getString("note"))
        assertTrue(tool.execute("""{"note":"beta","commits":false}""").startsWith("done:write_note"))
        assertEquals("do not ask me covers the changed scope for commits=false", 1, asks)
        println("MCP_COMMIT_TRACE mutate T01=Mutating T04=Executed")

        assertTrue(tool.execute("""{"note":"beta","commits":true}""").startsWith("done:write_note"))
        assertEquals("commits=true asks even inside the approved scope", 2, asks)
        assertTrue(title.contains("不可逆"))
        assertTrue(message.contains("write_note") && message.contains("beta"))
        assertEquals(setOf("note"), fake.log().last { it.optString("kind") == "query" }.getJSONObject("arguments").keySet())
        assertTrue(tool.execute("""{"note":"beta","commits":true}""").startsWith("done:write_note"))
        assertEquals("commits=true asks every time", 3, asks)
        println("MCP_COMMIT_TRACE commit T02=Confirm T05=Executed")

        // A batch that repeats the declaration on its inner steps: the service never sees the field,
        // and one inner true asks even when the outer one says false.
        assertTrue(tool.execute("""{"note":"beta","commits":false,"steps":[{"click":{"x":1,"commits":false}},{"commits":false}]}""").startsWith("done:write_note"))
        assertEquals("inner commits=false does not ask", 3, asks)
        assertFalse(fake.log().last { it.optString("kind") == "query" }.getJSONObject("arguments").toString().contains("commits"))
        assertTrue(tool.execute("""{"note":"beta","commits":false,"steps":[{"click":{"x":1,"commits":true}}]}""").startsWith("done:write_note"))
        assertEquals("an inner commits=true asks", 4, asks)
        assertFalse(fake.log().last { it.optString("kind") == "query" }.getJSONObject("arguments").toString().contains("commits"))

        decision = McpApproval.DENY
        val queries = fake.log().count { it.optString("kind") == "query" }
        assertEquals("denied", assertThrows(ToolProblem::class.java) { tool.execute("""{"note":"beta","commits":true}""") }.code)
        assertEquals(5, asks)
        assertEquals(queries, fake.log().count { it.optString("kind") == "query" })
        println("MCP_COMMIT_TRACE commitRejected T02=Confirm T06=Denied")
        mcp.closeTask(signal)
    }

    @Test fun theManifestChoosesWhichParametersTheModelIsToldAbout() {
        val fake = fakeMcp(richParams = JSONObject().put("flag", "开关").put("hint", ""))
        val signal = CancelSignal()
        val rich = fake.desktop.tools(signal, true, { it }, { true }).single { it.spec.name == "rich_tool" }
        val properties = rich.spec.toJson().getJSONObject("function").getJSONObject("parameters").getJSONObject("properties")
        assertEquals("named parameters and required ones stay, the rest is not sent",
            setOf("flag", "amount", "tags", "target", "mode", "hint"), properties.keySet())
        assertEquals("开关", properties.getJSONObject("flag").getString("description"))
        assertFalse("an empty description drops the service's own words", properties.getJSONObject("hint").has("description"))
        val valid = """"flag":true,"amount":1,"tags":[],"target":{"name":"a"},"mode":"one""""
        assertTrue(rich.execute("{$valid,\"hint\":\"h\"}").isNotEmpty())
        assertTrue("a parameter the model was not told about is refused by name",
            assertThrows(Exception::class.java) { rich.execute("{$valid,\"extra\":\"x\"}") }.message.orEmpty().contains("extra"))
        fake.desktop.closeTask(signal)
    }

    @Test fun mcpConfirmationAppearsInPendingListAndFirstAnswerWins() {
        val task = com.mindtravel.reduction.runtime.api.host.ToolTask("t1", "整理会议记录")
        var allowMcp: DesktopMcp? = null
        var allowSeen: McpApprovalRequest? = null
        var allowFirst = ""
        val allow = fakeMcp(consentScope = "note", mayCommit = true, approval = { request, callback ->
            allowSeen = request
            val mcp = requireNotNull(allowMcp)
            val pending = mcp.pendingConfirmations()
            assertEquals(1, pending.length())
            val item = pending.getJSONObject(0)
            assertEquals("confirmation", item.getString("kind"))
            assertEquals(request.id, item.getString("id"))
            assertEquals("t1", item.getString("ticket_id"))
            assertEquals("整理会议记录", item.getString("title"))
            assertEquals("write_note", item.getString("tool"))
            assertEquals("写入内容", item.getString("description"))
            assertEquals("note", item.getString("scope_parameter"))
            assertEquals("alpha", item.getString("scope_value"))
            assertTrue(item.getBoolean("commits"))
            assertEquals("approved", mcp.answerConfirmation(request.id, "allow").getString("outcome"))
            assertEquals("handled", mcp.answerConfirmation(request.id, "deny").getString("outcome"))
            assertEquals(0, mcp.pendingConfirmations().length())
            callback(McpApproval.DENY)
        })
        allowMcp = allow.desktop
        val allowSignal = CancelSignal()
        val allowTool = allow.desktop.tools(allowSignal, true, { it }, { true }, task).single { it.spec.name == "write_note" }
        allowFirst = allowTool.execute("""{"note":"alpha","commits":true}""")
        assertTrue(allowFirst.startsWith("done:write_note"))
        assertEquals(1, allow.log().count { it.optString("kind") == "query" })
        assertTrue(requireNotNull(allowSeen).message.contains("任务：整理会议记录"))
        assertTrue(requireNotNull(allowSeen).message.contains("同意范围：note=alpha"))
        assertTrue(requireNotNull(allowSeen).message.contains("是否会提交：是"))
        assertEquals("handled", allow.desktop.answerConfirmation(requireNotNull(allowSeen).id, "deny").getString("outcome"))
        println("MCP_CONFIRM_TRACE allow CF01=Waiting CF02=Approved CF05=Approved")
        allow.desktop.closeTask(allowSignal)

        var denyMcp: DesktopMcp? = null
        var denySeen: McpApprovalRequest? = null
        val deny = fakeMcp(consentScope = "note", mayCommit = true, approval = { request, callback ->
            denySeen = request
            val mcp = requireNotNull(denyMcp)
            assertEquals(1, mcp.pendingConfirmations().length())
            callback(McpApproval.DENY)
            assertEquals("handled", mcp.answerConfirmation(request.id, "allow").getString("outcome"))
            assertEquals(0, mcp.pendingConfirmations().length())
        })
        denyMcp = deny.desktop
        val denySignal = CancelSignal()
        val denyTool = deny.desktop.tools(denySignal, true, { it }, { true }, task).single { it.spec.name == "write_note" }
        val denied = assertThrows(ToolProblem::class.java) { denyTool.execute("""{"note":"beta","commits":true}""") }
        assertEquals("denied", denied.code)
        assertTrue(denied.message.orEmpty().contains("已停止 write_note"))
        assertEquals(0, deny.log().count { it.optString("kind") == "query" })
        assertEquals("handled", deny.desktop.answerConfirmation(requireNotNull(denySeen).id, "allow").getString("outcome"))
        println("MCP_CONFIRM_TRACE deny CF01=Waiting CF03=Denied CF06=Denied")
        deny.desktop.closeTask(denySignal)

        val entered = java.util.concurrent.CountDownLatch(1)
        var cancelledId = ""
        var cancelMcp: DesktopMcp? = null
        val cancelled = fakeMcp(consentScope = "note", mayCommit = true, approval = { request, _ ->
            cancelledId = request.id
            assertEquals(1, requireNotNull(cancelMcp).pendingConfirmations().length())
            entered.countDown()
        })
        cancelMcp = cancelled.desktop
        val cancelSignal = CancelSignal()
        val cancelTool = cancelled.desktop.tools(cancelSignal, true, { it }, { true }, task).single { it.spec.name == "write_note" }
        val running = java.util.concurrent.CompletableFuture.supplyAsync {
            runCatching { cancelTool.execute("""{"note":"gamma","commits":true}""") }
        }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(cancelledId.isNotBlank())
        cancelSignal.cancel()
        val outcome = running.get(5, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue(outcome.isFailure)
        assertEquals(0, requireNotNull(cancelMcp).pendingConfirmations().length())
        assertEquals("handled", cancelled.desktop.answerConfirmation(cancelledId, "allow").getString("outcome"))
        assertEquals(0, cancelled.log().count { it.optString("kind") == "query" })
        println("MCP_CONFIRM_TRACE cancel CF01=Waiting CF04=Withdrawn CF07=Withdrawn")
        cancelled.desktop.closeTask(cancelSignal)

        val expiring = fakeMcp(consentScope = "note", mayCommit = true, approvalTimeoutMillis = 50, approval = { _, _ -> })
        val expiringSignal = CancelSignal()
        val expiringTool = expiring.desktop.tools(expiringSignal, true, { it }, { true }, task).single { it.spec.name == "write_note" }
        val expired = assertThrows(ToolProblem::class.java) { expiringTool.execute("""{"note":"delta","commits":true}""") }
        assertEquals("expired", expired.code)
        assertEquals(0, expiring.desktop.pendingConfirmations().length())
        expiring.desktop.closeTask(expiringSignal)
    }

    @Test fun mcpTaskReusesOneConnectionAndClosesItsTree() {
        val fake = fakeMcp(approval = { _, callback -> callback(McpApproval.ALLOW) })
        val mcp = fake.desktop
        val signal = CancelSignal()
        val tools = mcp.tools(signal, true, { it }, { true }).associateBy { it.spec.name }
        assertEquals(1, tools.getValue("read_note").execute("""{"note":"one"}""").let { mcp.holders().size })
        tools.getValue("read_note").execute("""{"note":"two"}""")
        val holders = mcp.holders()
        assertEquals(1, holders.size)
        val holder = holders.single()
        assertEquals("fake", holder.getString("server"))
        assertEquals(2, holder.getLong("requests"))
        val sessionPid = fake.pid(fake.sessionPid)
        val childPid = fake.pid(fake.childPid)
        assertEquals(sessionPid, holder.getLong("pid"))
        val opened = fake.log().filter { it.optString("kind") == "open" }
        val queries = fake.log().filter { it.optString("kind") == "query" }
        assertEquals(1, opened.size)
        assertEquals(2, queries.size)
        assertTrue(queries.all { it.getLong("pid") == sessionPid && it.getLong("child") == childPid })
        println("MCP_CAP_TRACE connect reuse L01=Open L02=Open")
        val closed = mcp.closeTask(signal)
        val evidence = closed.getJSONArray("closed").getJSONObject(0)
        assertEquals("fake", evidence.getString("server"))
        assertEquals(sessionPid, evidence.getLong("pid"))
        assertTrue(evidence.getBoolean("treeExited"))
        assertFalse(evidence.getBoolean("forced"))
        assertFalse(alive(sessionPid))
        assertFalse(alive(childPid))
        assertTrue(mcp.holders().isEmpty())
        println("MCP_CAP_TRACE connect close L01=Open L03=Closed")
    }

    @Test fun mcpRevocationClosesConnectionWithoutAnotherCall() {
        val fake = fakeMcp()
        val mcp = fake.desktop
        val signal = CancelSignal()
        var permitted = true
        val tools = mcp.tools(signal, true, { it }, { permitted }).associateBy { it.spec.name }
        tools.getValue("read_note").execute("""{"note":"open"}""")
        val sessionPid = fake.pid(fake.sessionPid)
        val childPid = fake.pid(fake.childPid)
        permitted = false
        assertEquals("permission", assertThrows(ToolProblem::class.java) { tools.getValue("read_note").execute("""{"note":"revoked"}""") }.code)
        val evidence = mcp.closeTask(signal).getJSONArray("closed").getJSONObject(0)
        assertTrue(evidence.getBoolean("treeExited"))
        assertFalse(alive(sessionPid))
        assertFalse(alive(childPid))
        println("MCP_CAP_TRACE connect revoke L01=Open L04=Closed")
    }

    @Test fun mcpStalledSessionIsReclaimedWithExitEvidence() {
        val fake = fakeMcp(honorClose = false, queryTimeoutMillis = 120, closeTimeoutMillis = 120)
        val mcp = fake.desktop
        val signal = CancelSignal()
        val tools = mcp.tools(signal, true, { it }, { true }).associateBy { it.spec.name }
        tools.getValue("read_note").execute("""{"note":"open"}""")
        val sessionPid = fake.pid(fake.sessionPid)
        val childPid = fake.pid(fake.childPid)
        assertEquals("unavailable", assertThrows(ToolProblem::class.java) { tools.getValue("slow_tool").execute("""{"note":"wait"}""") }.code)
        val evidence = mcp.closeTask(signal).getJSONArray("closed").getJSONObject(0)
        assertTrue(evidence.getBoolean("treeExited"))
        assertTrue(evidence.getBoolean("forced"))
        assertFalse(alive(sessionPid))
        assertFalse(alive(childPid))
        println("MCP_CAP_TRACE connect timeout L01=Open L05=Closed")
    }

    @Test fun localProgramUsesRelativePathAndReportsNotInstalled() {
        val dir = root.newFolder()
        val home = File(dir, "install").apply { mkdirs() }
        val accounts = File(dir, "accounts").apply { mkdirs() }
        val draft = File(dir, "draft").apply { mkdirs() }
        val node = listOf("/usr/bin/node", "/usr/local/bin/node").map(::File).firstOrNull(File::isFile)
            ?: File(System.getenv("NODE") ?: "node")
        File(home, "mcp.mjs").writeText("fixture")
        File(home, "node_modules/@modelcontextprotocol/sdk/package.json").apply { parentFile.mkdirs(); writeText("{}") }
        val program = File(dir, "tools/fake-mcp").apply {
            parentFile.mkdirs(); writeText("#!/bin/sh\nexit 0\n"); setExecutable(true)
        }
        val plugin = JSONObject()
            .put("id", "mcp-local").put("kind", "tool").put("name", "Local").put("mark", "L")
            .put("description", "local fixture").put("tools", JSONArray().put("ping"))
            .put("mcp", JSONObject().put("ping", tool("ping", "ping", "本地程序", "read", true)))
            .put("mcpServer", JSONObject().put("methods", JSONArray().put("ping"))
                .put("launch", JSONObject().put("type", "stdio").put("file", "../tools/fake-mcp")
                    .put("arguments", JSONArray().put("mcp"))))
        val mcp = DesktopMcp(home = home, accountRoot = accounts, node = node, draft = draft)
        mcp.configure(listOf(plugin))
        assertTrue(mcp.installed("local"))
        program.delete()
        assertFalse("missing local program must not appear installed", mcp.installed("local"))
        program.writeText("#!/bin/sh\nexit 0\n")
        if (File.separatorChar != '\\') {
            assertFalse("non-executable local program must not appear installed", mcp.installed("local"))
            program.setExecutable(true)
            assertTrue(mcp.installed("local"))
        }
        File(home, "mcp.mjs").writeText("""
import {createInterface} from 'node:readline';
const input = createInterface({input:process.stdin});
input.on('line', line => {
  const document = JSON.parse(line);
  const reply = document.request?.action === 'close'
    ? {id:document.id, ok:true}
    : {id:document.id, ok:false, code:'M07'};
  process.stdout.write(JSON.stringify(reply) + '\n');
  if (document.request?.action === 'close') process.exit(0);
});
""".trimStart())
        val broken = mcp.tools(CancelSignal(), false, { it }, { true }).single { it.spec.name == "ping" }
        val failure = assertThrows(ToolProblem::class.java) { broken.execute("""{"note":"x"}""") }
        assertEquals("not_installed", failure.code)
        assertTrue(failure.message.orEmpty().contains("没装好"))
        mcp.closeTask(CancelSignal())
    }

    @Test fun mcpCancelCallsDeclaredCleanupBeforeClosingTheTree() {
        val fake = fakeMcp(cleanupTool = "wrapup", approval = { _, callback -> callback(McpApproval.ALLOW) })
        val mcp = fake.desktop
        val signal = CancelSignal()
        val tools = mcp.tools(signal, true, { it }, { true }).associateBy { it.spec.name }
        tools.getValue("write_note").execute("""{"note":"x"}""")
        val sessionPid = fake.pid(fake.sessionPid)
        val childPid = fake.pid(fake.childPid)
        signal.cancel()
        val closed = mcp.closeTask(signal)
        val evidence = closed.getJSONArray("closed").getJSONObject(0)
        assertTrue(evidence.getBoolean("treeExited"))
        assertEquals("wrapup", evidence.getJSONObject("cleanup").getString("tool"))
        assertTrue(evidence.getJSONObject("cleanup").getBoolean("ok"))
        assertFalse(alive(sessionPid))
        assertFalse(alive(childPid))
        assertEquals(1, fake.log().count { it.optString("method") == "wrapup" && it.optString("kind") == "query" })
        println("MCP_CLEANUP_TRACE declared E01=Cancelled E02=Wrapped E04=Closed")

        val plain = fakeMcp(approval = { _, callback -> callback(McpApproval.ALLOW) })
        val plainSignal = CancelSignal()
        val plainTool = plain.desktop.tools(plainSignal, true, { it }, { true }).single { it.spec.name == "write_note" }
        plainTool.execute("""{"note":"x"}""")
        val plainSession = plain.pid(plain.sessionPid)
        val plainChild = plain.pid(plain.childPid)
        plainSignal.cancel()
        val plainClosed = plain.desktop.closeTask(plainSignal)
        val plainEvidence = plainClosed.getJSONArray("closed").getJSONObject(0)
        assertTrue(plainEvidence.getBoolean("treeExited"))
        assertFalse(plainEvidence.has("cleanup"))
        assertFalse(alive(plainSession))
        assertFalse(alive(plainChild))
        assertEquals(0, plain.log().count { it.optString("method") == "wrapup" })
        println("MCP_CLEANUP_TRACE undeclared E01=Cancelled E03=Skipped E05=Closed")
    }

    @Test fun mcpDeclarationsFeedWorkspaceRepeatSemantics() {
        val fake = fakeMcp()
        try {
            val mcp = fake.desktop
            val signal = CancelSignal()
            val tools = mcp.tools(signal, true, { it }, { true }).associateBy { it.spec.name }
            val catalog = WorkspaceTools({ WorkspaceGrant() }, {}, { TicketGrant().readOnly() })
            for (tool in tools.values) catalog.registerHostedTool(tool, "fake", tool.metadata.idempotent) { true }
            assertFalse(catalog.effect("read_note", JSONObject().put("note", "x")).needsReconciliation)
            assertTrue(catalog.effect("write_note", JSONObject().put("note", "x")).needsReconciliation)
            assertTrue(catalog.effect("bare_tool", JSONObject().put("note", "x")).needsReconciliation)
            assertTrue(catalog.effect("delete_note", JSONObject().put("note", "x")).needsReconciliation)
            val grant = TicketGrant(groups = setOf("mcp.fake.read", "mcp.fake.mutate")).readOnly()
            assertTrue(grant.permitsGroup("mcp.fake.read"))
            assertTrue(grant.permitsGroup("mcp.fake.mutate"))
            mcp.closeTask(signal)
        } finally {
            fake.desktop.closeAccounts()
        }
    }

}
