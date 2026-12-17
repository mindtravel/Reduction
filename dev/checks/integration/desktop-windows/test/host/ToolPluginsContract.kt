package com.mindtravel.reduction.checks.desktopwindows.host

import com.mindtravel.reduction.checks.desktopwindows.host.tools.verifyAssistantToolBinding
import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolExposure
import com.mindtravel.reduction.app.desktophost.host.DesktopCardLibrary
import com.mindtravel.reduction.plugin.device.desktopcapture.PenAnnotationAccess
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins
import com.mindtravel.reduction.runtime.workspace.objects
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import org.json.JSONObject
import java.io.File

internal fun verifyToolPlugins(temp: File) {
    verifyAssistantToolBinding(temp)
    val config = File(temp, "tool-plugins-check").apply { mkdirs() }
    val data = File(temp, "tool-plugins-library")
    fun openPlugins() = ToolPlugins(config).also { it.bindLibrary(LibrarySettings(DesktopCardLibrary.openStore(data))) }
    val plugins = openPlugins()
    val phoneTools = setOf("mika_phone_task", "mika_phone_status", "mika_phone_reply", "mika_phone_cancel")
    val expected = mapOf("zhihu" to setOf("zhihu", "zhihu_cli"), "arxiv" to setOf("arxiv_pdf"),
        "github" to setOf("github_repository"), "alphaxiv" to setOf("alphaxiv_discover"), "mika-phone" to phoneTools,
        "tailscale" to setOf("tailscale_status", "tailscale_config_read", "tailscale_config_write"),
        "mcp-xhs" to setOf("xhs_search_feeds", "xhs_list_feeds", "xhs_get_feed_detail"),
        "mcp-demo" to setOf("demo_echo"),
        "mcp-outlook" to setOf("outlook_list_mail_messages", "outlook_get_mail_message"),
        "mcp-rss" to setOf("rss_search_rss", "rss_get_latest_rss"),
        "mcp-wcu" to setOf("win_launch_app", "win_health", "win_snapshot", "win_accessibility_tree", "win_list_windows", "win_find", "win_element_info", "win_click", "win_double_click", "win_move", "win_drag", "win_scroll", "win_type_text", "win_keypress", "win_focus", "win_invoke", "win_set_value", "win_activate_window", "win_wait", "win_ocr", "win_screenshot", "win_wait_for", "win_close_window", "win_move_window", "win_batch", "win_tools"),
        "mcp-cua" to setOf("list_windows", "get_window_state", "zoom", "verify_state", "set_window_frame",
            "click", "double_click", "right_click", "drag", "type_text", "press_key", "hotkey", "set_value",
            "scroll", "move_cursor",
            "run_steps", "run_script", "bring_to_front", "parse_visual_regions", "get_guide", "get_desktop_state", "get_screen_size", "get_cursor_position", "list_apps", "launch_app", "kill_app", "invoke_menu", "clipboard_read", "clipboard_write", "browser_prepare", "get_browser_state", "page", "browser_navigate", "browser_click", "browser_type", "browser_pointer", "browser_select", "browser_dialog", "browser_download", "browser_set_input_files", "browser_motion_policy", "start_session", "get_session", "list_sessions", "end_session", "get_agent_cursor_state", "set_agent_cursor_enabled", "set_agent_cursor_badge", "set_agent_cursor_motion", "set_agent_cursor_theme", "get_recording_state", "start_recording", "stop_recording", "get_config", "set_config", "install_extension", "check_permissions", "check_for_update", "health_report", "debug_window_info"))
    val entries = plugins.settings(JSONObject()).getJSONArray("plugins").objects().toList()
    check(entries.filter { it.getJSONArray("tools").length() > 0 }
        .associate { item -> item.getString("id") to item.getJSONArray("tools").let { names ->
            (0 until names.length()).map(names::getString).toSet()
        } } == expected)
    check(entries.filter { it.getString("kind") == "device" }.all { it.getString("deviceProvider").isNotEmpty() })
    check(entries.filter { it.getString("id").startsWith("mcp-") }.all { !it.getBoolean("installed") && !it.getBoolean("enabled") })
    fun groupToggle(id: String, enabled: Boolean) = plugins.settings(JSONObject().put("id",id).put("enabled",enabled))
    val pen = entries.single { it.getString("id") == "pen-input" }
    val annotation = entries.single { it.getString("id") == "pen-annotation" }
    check(pen.getString("kind") == "device" && annotation.getString("kind") == "skill")
    val skill = com.mindtravel.reduction.plugin.skill.PromptPack.resource(annotation.getString("resource"))
    check(skill.isSkill && skill.id == "skill/pen-annotation" && skill.body.isNotBlank())
    fun setAutoStart(value: Boolean) = plugins.settings(JSONObject().put("id","pen-input").put("autoStart",value))
    fun verifyAnnotation(autoStart: Boolean) {
        val restored = openPlugins()
        check(restored.annotationAvailable())
        check(restored.annotationAccess() == PenAnnotationAccess(true, autoStart))
        val penRow = restored.settings(JSONObject()).getJSONArray("plugins").objects().single { it.getString("id") == "pen-input" }
        check(penRow.getBoolean("autoStart") == autoStart)
        check(restored.annotationInstructions() == skill.body)
    }
    verifyAnnotation(false)
    check(!pen.getBoolean("autoStart") && !annotation.has("autoStart"))
    for (invalid in listOf(
        JSONObject().put("id","pen-input").put("autoStart","true"),
        JSONObject().put("id","pen-annotation").put("autoStart",true)
    )) check(runCatching { plugins.settings(invalid) }.isFailure)
    plugins.settings(JSONObject().put("id","pen-input").put("enabled",true).put("autoStart",false))
    setAutoStart(true)
    verifyAnnotation(true)
    setAutoStart(false)
    verifyAnnotation(false)
    for (id in listOf("zhihu","arxiv","pen-input","pen-annotation","mika-phone","tailscale","mcp-xhs","mcp-demo")) {
        check(runCatching { groupToggle(id, false) }.isFailure)
    }
    // An old switch file is not read; installed plugins stay enabled.
    File(config, "tool-plugins.json").writeText("""["arxiv"]""")
    check(openPlugins().permits("arxiv_pdf"))
    val gazeIds = setOf("eyetrax", "eyegestures", "webgazer")
    fun activeGaze(state: JSONObject) = state.getJSONArray("plugins").objects()
        .filter { it.optString("exclusiveGroup") == "gaze" && it.getBoolean("enabled") }
        .map { it.getString("id") }.toSet()
    check(entries.filter { it.optString("exclusiveGroup") == "gaze" }
        .map { it.getString("id") }.toSet() == gazeIds)
    check(activeGaze(plugins.settings(JSONObject())).isEmpty())
    for (id in gazeIds) {
        check(activeGaze(groupToggle(id, true)) == setOf(id))
        check(activeGaze(openPlugins().settings(JSONObject())) == setOf(id))
    }
    check(activeGaze(groupToggle("eyetrax", false)) == setOf("webgazer"))
    check(activeGaze(groupToggle("webgazer", false)).isEmpty())
    check(activeGaze(openPlugins().settings(JSONObject())).isEmpty())
    for ((id, tools) in expected.filterKeys { !it.startsWith("mcp-") }) {
        check(tools.all(plugins::permits))
    }
    check(plugins.permits("read_workspace"))
    val inFlight = openPlugins().nativeTools()
    check(inFlight.map { it.spec.name }.toSet() == phoneTools + expected.getValue("tailscale"))
    val localAssistant = plugins.assistantTools(AssistantToolExposure.LOCAL)
    val pairedAssistant = plugins.assistantTools(AssistantToolExposure.PAIRED_PHONE)
    check(localAssistant.registry.specs().map { it.name }.toSet().containsAll(phoneTools))
    check(phoneTools.none(pairedAssistant::permitsInferenceTool))
    check(pairedAssistant.registry.specs().none { it.name in phoneTools })
    val previousDeclarations = org.json.JSONArray(com.mindtravel.reduction.runtime.tool.registry.ToolRegistry(
        plugins.packages.tools() + plugins.nativeTools()).specs().map { it.toResponsesJson() })
    check(previousDeclarations.similar(org.json.JSONArray(localAssistant.registry.specs().map { it.toResponsesJson() })))
    MikaRegistryContract.verify(config)
    val pendingWorkspace = WorkspaceTools({ com.mindtravel.reduction.runtime.permissions.WorkspaceGrant() }, {})
    plugins.registerNativeTools(pendingWorkspace)
    check(pendingWorkspace.tools.map { it.spec.name }.toSet().containsAll(phoneTools))
    val updates = java.util.concurrent.Executors.newFixedThreadPool(gazeIds.size)
    try {
        val switches = gazeIds.map { id ->
            updates.submit<Boolean> { activeGaze(groupToggle(id, true)) == setOf(id) }
        }
        check(switches.all { it.get() })
        check(activeGaze(plugins.settings(JSONObject())).single() in gazeIds)
    } finally {
        updates.shutdown()
    }
    val zhihu = plugins.guard(com.mindtravel.reduction.plugin.tool.zhihu.ZhihuCliTool())
    val advertised = com.mindtravel.reduction.runtime.tool.registry.ToolRegistry(listOf(zhihu)).specs().single()
    val shipped = requireNotNull(ToolPlugins::class.java.getResourceAsStream("/plugins/zhihu-cli-tool.json"))
        .bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
    check(shipped.similar(advertised.toResponsesJson()))
    check(shipped.getJSONObject("parameters").similar(advertised.toJson().getJSONObject("function").getJSONObject("parameters")))
    check(shipped.getJSONObject("parameters").getJSONObject("properties").getJSONObject("limit").getInt("maximum") == 50)
    var calls = 0
    val native = plugins.guard(object : ChatTool {
        override val spec = ToolSpec("zhihu_cli","test",emptyList())
        override fun execute(argumentsJson: String): String { calls++; return "result" }
    })
    check(native.execute("{}") == "result" && calls == 1)
    check(runCatching { groupToggle("read_workspace", false) }.isFailure)
    check(runCatching { plugins.settings(JSONObject().put("id","arxiv").put("enabled","false")) }.isFailure)
    check(plugins.publicCardPrivacy() == "redact-private")
    val privacy = desktopPublicPrivacy(plugins::publicCardPrivacy)
    val original = "<p>public <card-private>author-only</card-private> text</p>"
    check(privacy.project(original) == "<p>public  text</p>")
    check(runCatching { privacy.project("<p><card-private>unfinished</p>") }.isFailure)
    val attachment = "a".repeat(32)
    check(PublicCardPrivacy.hasMediaReference("<img data-asset=\"a_$attachment\">", attachment))
    check(PublicCardPrivacy.hasMediaReference("<img src=\"/card-media/file/$attachment\">", attachment))
    check(!PublicCardPrivacy.hasMediaReference("<p>media:${attachment}2</p>", attachment))
    groupToggle("block-private", true)
    val restored = openPlugins()
    check(restored.publicCardPrivacy() == "block-private")
    check(runCatching { privacy.project(original) }.isFailure)
    check(privacy.project("<p>public text</p>") == "<p>public text</p>")
    check(runCatching { groupToggle("block-private", false) }.isFailure)
    groupToggle("redact-private", true)
    check(restored.publicCardPrivacy() == "redact-private")
    verifyCapabilityPackages(config)
}
