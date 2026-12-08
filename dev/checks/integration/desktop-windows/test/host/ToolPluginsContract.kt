package com.mindtravel.reduction.checks.desktopwindows.host

import com.mindtravel.reduction.checks.desktopwindows.host.tools.verifyAssistantToolBinding
import com.mindtravel.reduction.plugin.harness.opencode.OpenCodeHarness
import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopRuntime

import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolExposure
import com.mindtravel.reduction.app.desktophost.host.DesktopCardLibrary
import com.mindtravel.reduction.plugin.device.desktopcapture.PenAnnotationAccess
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins

import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools

import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.runtime.api.model.ToolSpec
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
        "opencode" to setOf("opencode"))
    val entries = plugins.settings(JSONObject()).getJSONArray("plugins").objects().toList()
    check(entries.filter { it.getJSONArray("tools").length() > 0 }
        .associate { item -> item.getString("id") to item.getJSONArray("tools").let { names ->
            (0 until names.length()).map(names::getString).toSet()
        } } == expected)
    check(entries.filter { it.getString("kind") == "device" }.all { it.getString("deviceProvider").isNotEmpty() })
    fun toggle(id: String, enabled: Boolean) = plugins.settings(JSONObject().put("id",id).put("enabled",enabled))
    val companyHarness = plugins.packages.selected("harness", "builtin")
    check(entries.single { it.getString("id") == "opencode" }.getString("kind") == "harness")
    check(!plugins.permits("opencode"))
    toggle("opencode", true)
    check(openPlugins().permits("opencode"))
    check(plugins.packages.selected("harness", "builtin") == companyHarness)
    toggle("opencode", false)
    check(!openPlugins().permits("opencode"))
    check(plugins.packages.selected("harness", "builtin") == companyHarness)
    val pen = entries.single { it.getString("id") == "pen-input" }
    val completedData = File(temp, "completed-opencode")
    val completedRun = File(completedData, "opencode/runs/00000000-0000-4000-8000-000000000001").apply { mkdirs() }
    File(completedRun, "state.json").writeText(JSONObject().put("status", "done").toString())
    val current = com.mindtravel.reduction.runtime.config.AppSettings()
    val proposed = current.copy(agentDirectories = listOf(com.mindtravel.reduction.runtime.permissions.AgentDirectory(temp.path, false, projectId = "company")))
    val openCode = OpenCodeHarness(completedData, { current }, { false }, platform = DesktopRuntime.company)
    var settingsSaved = false
    openCode.updatePermissions(current, proposed) { settingsSaved = true }
    check(settingsSaved && openCode.changePermissions { true })
    check(!File(completedData, "opencode/control.lock").exists()) { "Completed OpenCode history unnecessarily started its executor" }
    val annotation = entries.single { it.getString("id") == "pen-annotation" }
    check(pen.getString("kind") == "device" && annotation.getString("kind") == "skill")
    val skill = com.mindtravel.reduction.plugin.skill.PromptPack.resource(annotation.getString("resource"))
    check(skill.isSkill && skill.id == "skill/pen-annotation" && skill.body.isNotBlank())
    // Exercise the same binding the host uses for submission, with an independent config read each time.
    fun setAutoStart(value: Boolean) = plugins.settings(JSONObject().put("id","pen-input").put("autoStart",value))
    fun verifyAnnotation(expected: Boolean, autoStart: Boolean = false) {
        val restored = openPlugins()
        check(restored.annotationAvailable() == expected)
        check(restored.annotationAccess() == PenAnnotationAccess(expected, autoStart))
        val penRow = restored.settings(JSONObject()).getJSONArray("plugins").objects().single { it.getString("id") == "pen-input" }
        check(penRow.getBoolean("autoStart") == autoStart)
        if (expected) check(restored.annotationInstructions() == skill.body)
        else check(runCatching { restored.annotationInstructions() }.exceptionOrNull() is IllegalStateException)
    }
    verifyAnnotation(false)
    check(!pen.getBoolean("autoStart") && !annotation.has("autoStart"))
    check(runCatching { setAutoStart(true) }.isFailure)
    toggle("pen-input", true)
    verifyAnnotation(false)
    check(runCatching { setAutoStart(true) }.isFailure)
    toggle("pen-annotation", true)
    verifyAnnotation(true)
    for (invalid in listOf(
        JSONObject().put("id","pen-input").put("autoStart","true"),
        JSONObject().put("id","pen-input").put("enabled",true).put("autoStart",true),
        JSONObject().put("id","pen-annotation").put("autoStart",true)
    )) check(runCatching { plugins.settings(invalid) }.isFailure)
    setAutoStart(true)
    verifyAnnotation(true,true)
    setAutoStart(false)
    verifyAnnotation(true)
    setAutoStart(true)
    toggle("pen-input", false)
    verifyAnnotation(false)
    toggle("pen-input", true)
    verifyAnnotation(true)
    setAutoStart(true)
    toggle("pen-annotation", false)
    verifyAnnotation(false)
    toggle("pen-annotation", true)
    verifyAnnotation(true)
    toggle("pen-annotation", false)
    setAutoStart(false)
    toggle("pen-input", false)
    val gazeIds = setOf("eyetrax", "eyegestures", "webgazer")
    fun activeGaze(state: JSONObject) = state.getJSONArray("plugins").objects()
        .filter { it.optString("exclusiveGroup") == "gaze" && it.getBoolean("enabled") }
        .map { it.getString("id") }.toSet()
    check(entries.filter { it.optString("exclusiveGroup") == "gaze" }
        .map { it.getString("id") }.toSet() == gazeIds)
    check(activeGaze(plugins.settings(JSONObject())).isEmpty())
    for (id in gazeIds) {
        check(activeGaze(toggle(id, true)) == setOf(id))
        check(activeGaze(openPlugins().settings(JSONObject())) == setOf(id))
    }
    check(activeGaze(toggle("eyetrax", false)) == setOf("webgazer"))
    check(activeGaze(toggle("webgazer", false)).isEmpty())
    check(activeGaze(openPlugins().settings(JSONObject())).isEmpty())

    for ((id, tools) in expected.filterKeys { it !in setOf("mika-phone", "tailscale", "opencode") }) {
        check(tools.all(plugins::permits))
        toggle(id, false)
        check(tools.none(openPlugins()::permits))
        check(plugins.permits("read_workspace"))
        toggle(id, true)
    }
    val tailscaleTools = expected.getValue("tailscale")
    check(tailscaleTools.none(plugins::permits))
    toggle("tailscale", true)
    check(tailscaleTools.all(openPlugins()::permits))
    toggle("tailscale", false)
    // Upgrading a pre-Mika config must keep its old switches and require the phone opt-in.
    File(config, "tool-plugins.json").writeText("""["arxiv"]""")
    check(!openPlugins().permits("arxiv_pdf") && openPlugins().nativeTools().map { it.spec.name }.toSet() == phoneTools + tailscaleTools)
    check(phoneTools.none(plugins::permits))
    toggle("mika-phone", true)
    val inFlight = openPlugins().nativeTools()
    check(inFlight.map { it.spec.name }.toSet() == phoneTools + tailscaleTools)
    val localAssistant = plugins.assistantTools(AssistantToolExposure.LOCAL)
    val pairedAssistant = plugins.assistantTools(AssistantToolExposure.PAIRED_PHONE)
    check(localAssistant.registry.specs().map { it.name }.toSet().containsAll(phoneTools))
    check(phoneTools.none(pairedAssistant::permitsInferenceTool))
    check(pairedAssistant.registry.specs().none { it.name in phoneTools })
    val previousDeclarations = org.json.JSONArray(com.mindtravel.reduction.runtime.tool.registry.ToolRegistry(
        plugins.packages.tools() + plugins.nativeTools()).specs().map { it.toResponsesJson() })
    check(previousDeclarations.similar(org.json.JSONArray(localAssistant.registry.specs().map { it.toResponsesJson() })))
    check(!plugins.permits("arxiv_pdf") && phoneTools.all(openPlugins()::permits))
    MikaRegistryContract.verify(config)
    val pendingWorkspace = WorkspaceTools({ com.mindtravel.reduction.runtime.permissions.WorkspaceGrant() }, {})
    plugins.registerNativeTools(pendingWorkspace)
    val pendingStatus = pendingWorkspace.tools.single { it.spec.name == "mika_phone_status" }
    toggle("mika-phone", false)
    check(openPlugins().nativeTools().map { it.spec.name }.toSet() == phoneTools + tailscaleTools)
    check(pendingWorkspace.tools.map { it.spec.name }.toSet().containsAll(phoneTools))
    for (tool in inFlight + pendingStatus + localAssistant.tools.filter { it.spec.name in phoneTools }) {
        val failure = runCatching { tool.execute("{}") }.exceptionOrNull()
        check(failure is com.mindtravel.reduction.runtime.loading.tool.ToolProblem && failure.code == "permission")
    }
    toggle("arxiv", true)
    val updates = java.util.concurrent.Executors.newFixedThreadPool(gazeIds.size)
    try {
        val switches = gazeIds.map { id ->
            updates.submit<Boolean> { activeGaze(toggle(id, true)) == setOf(id) }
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
        override fun execute(argumentsJson: String): String {
            calls++
            toggle("zhihu", false)
            return "result after revocation"
        }
    })
    check(runCatching { native.execute("{}") }.isFailure && calls == 1)
    check(runCatching { native.execute("{}") }.isFailure && calls == 1)
    check(runCatching { toggle("read_workspace", false) }.isFailure)
    check(runCatching { plugins.settings(JSONObject().put("id","arxiv").put("enabled","false")) }.isFailure)
    check(plugins.publicCardPrivacy() == "redact-private")
    val privacy = desktopPublicPrivacy(plugins::publicCardPrivacy)
    val original = "<p>public <card-private>author-only</card-private> text</p>"
    check(privacy.project(original) == "<p>public  text</p>")
    check(runCatching { privacy.project("<p><card-private>unfinished</p>") }.isFailure)
    val attachment = "a".repeat(32)
    check(PublicCardPrivacy.hasMediaReference("<img data-attachment=\"media:$attachment\">", attachment))
    check(PublicCardPrivacy.hasMediaReference("<img src=\"/card-media/file/$attachment\">", attachment))
    check(!PublicCardPrivacy.hasMediaReference("<p>media:${attachment}2</p>", attachment))
    toggle("block-private", true)
    val restored = openPlugins()
    check(restored.publicCardPrivacy() == "block-private")
    check(runCatching { privacy.project(original) }.isFailure)
    check(privacy.project("<p>public text</p>") == "<p>public text</p>")
    check(runCatching { toggle("block-private", false) }.isFailure)
    toggle("redact-private", true)
    check(restored.publicCardPrivacy() == "redact-private")
    verifyCapabilityPackages(config)

}
