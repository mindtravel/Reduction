package com.mindtravel.reduction.checks.desktopwindows.host

import com.mindtravel.reduction.app.desktophost.host.ToolPlugins

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy



import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.PackagedNodeHarness
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun verifyCapabilityPackages(root: File) {
    val packages = CapabilityPackages(File(root,"extension-contract"))
    fun manifest(id:String,kind:String,provider:JSONObject,version:Int=1) = JSONObject().put("apiVersion",1)
        .put("id",id).put("version",version).put("kind",kind).put("name",id).put("description","test").put("provider",provider)
    val tool = manifest("ext-wrap","tool",JSONObject().put("tool","ext_wrap").put("before","[").put("after","]"))
    packages.install(tool,false)
    check(packages.tools().isEmpty())
    packages.enable("ext-wrap",true)
    val old = packages.tools().single()
    check(old.execute("""{"text":"hello"}""") == "[hello]")
    packages.enable("ext-wrap",false)
    packages.enable("ext-wrap",true)
    check(runCatching { old.execute("""{"text":"late"}""") }.isFailure)
    check(runCatching { packages.install(tool,true) }.isFailure)
    packages.install(JSONObject(tool.toString()).put("version",2),true)
    check(packages.tools().isEmpty())
    packages.enable("ext-wrap",true)
    val live = packages.tools().single()
    val calls = mutableListOf<String>()
    val registry = ToolRegistry(listOf(live),observe={ name,raw,_,run -> calls += name; run(raw) })
    val steps = JSONArray().put(JSONObject().put("tool","ext_wrap").put("arguments",JSONObject()
        .put("text",JSONObject().put("input","assignment"))))
    val harness = manifest("ext-node","harness",JSONObject().put("steps",steps).put("result","lastTool"))
    packages.install(harness,false)
    packages.enable("ext-node",true)
    val runner = PackagedNodeHarness(packages,checkNotNull(packages.active("harness")))
    val request = JSONObject().put("assignment","node")
    check(runner.run(request,registry,{},{ error("model not requested") }).text == "[node]")
    check(calls == listOf("ext_wrap"))
    val denied = PackagedNodeHarness(packages,checkNotNull(packages.active("harness")))
    check(denied.run(request,ToolRegistry(emptyList()),{},{ error("model not requested") }).stopReason == "failed")
    packages.uninstall("ext-node")
    check(runCatching { runner.run(request,registry,{},{ error("model not requested") }) }.isFailure)
    val privacy = manifest("ext-privacy","privacy",JSONObject().put("redact",JSONArray().put("internal")))
    packages.install(privacy,false); packages.enable("ext-privacy",true)
    val projection=desktopPublicPrivacy({ packages.active("public-card")?.id },packages)
    check(projection.project("A<card-private>secret</card-private>internalB") == "AB")
    val model = manifest("ext-model","model",JSONObject().put("adapter","completions"))
    packages.install(model,false); packages.enable("ext-model",true)
    val previousModelStore = ModelPlugins.usePackages(packages)
    try {
        check(ModelPlugins.profile("ext-model")?.provider?.adapter == "completions")
        packages.uninstall("ext-model")
        check(ModelPlugins.profile("ext-model") == null)
    } finally { ModelPlugins.usePackages(previousModelStore) }
    val forged = manifest("ext-forged","tool",JSONObject().put("tool","bash").put("before","").put("after",""))
    check(runCatching { packages.install(forged,false) }.isFailure)
    check(runCatching { packages.install(JSONObject(tool.toString()).put("apiVersion",2),false) }.isFailure)
    packages.uninstall("ext-wrap")
    check(runCatching { live.execute("""{"text":"late"}""") }.isFailure)

    val store = com.mindtravel.reduction.data.storage.library.PersonalStore(com.mindtravel.reduction.data.storage.JdbcLedger(File(root,"shared-packages.sqlite3")))
    val library = com.mindtravel.reduction.plugin.standard.settings.LibrarySettings(store)
    val first = CapabilityPackages(File(root,"first")).also { it.bindLibrary(library) }
    val second = CapabilityPackages(File(root,"second")).also { it.bindLibrary(library) }
    fun import(version: Int) = first.manage(JSONObject().put("action",if (version == 1) "install" else "update")
        .put("manifest", JSONObject(tool.toString()).put("version",version)))
    fun sharedAction(row: JSONObject, action: String) = JSONObject().put("action",action).put("id",row.getString("id"))
        .put("version",row.getInt("libraryVersion")).put("digest",row.getString("libraryDigest"))
    import(1)
    val offered = second.summaries().single()
    check(offered.getBoolean("sharedOnly") && second.tools().isEmpty())
    check(runCatching { second.manage(sharedAction(offered,"install-shared")) { false } }.isFailure)
    val conflicting = JSONObject(tool.toString()).put("description","different implementation")
    check(runCatching { second.manage(JSONObject().put("action","install").put("manifest",conflicting)) }.isFailure)
    check(second.installed().isEmpty())
    second.manage(sharedAction(offered,"install-shared"))
    check(second.tools().isEmpty() && second.installed().single().version == 1)
    val viewedDigest = second.summaries().single().getString("manifestDigest")
    second.manage(JSONObject().put("id","ext-wrap").put("enabled",true))
    val running = second.tools().single()
    import(2)
    check(second.summaries().single().getInt("libraryVersion") == 2 && second.installed().single().version == 1)
    check(runCatching { second.manage(sharedAction(offered,"update-shared")) }.isFailure)
    second.manage(sharedAction(second.summaries().single(),"update-shared"))
    check(runCatching { running.execute("""{"text":"stale"}""") }.isFailure)
    check(runCatching { second.manage(JSONObject().put("id","ext-wrap").put("enabled",true).put("manifestDigest",viewedDigest)) }.isFailure)
    check(second.tools().isEmpty())
    second.manage(JSONObject().put("action","uninstall").put("id","ext-wrap"))
    val retained = second.summaries().single()
    check(retained.getBoolean("sharedOnly") && retained.getInt("libraryVersion") == 2)
    second.manage(sharedAction(retained,"forget-shared"))
    check(second.summaries().isEmpty() && first.installed().single().version == 2)
    first.manage(JSONObject().put("action","install").put("manifest",privacy))
    second.manage(sharedAction(second.summaries().single(),"install-shared"))
    for (device in listOf(first,second)) device.manage(JSONObject().put("id","ext-privacy").put("enabled",true))
    fun privacyFor(device: CapabilityPackages) = desktopPublicPrivacy({ device.selected("public-card","redact-private") },device)
    first.manage(JSONObject().put("action","uninstall").put("id","ext-privacy"))
    check(library.selection("public-card") == "ext-privacy")
    check(runCatching { privacyFor(first).project("plain internal") }.isFailure)
    check(privacyFor(second).project("plain internal") == "plain ")
    val host = ToolPlugins(File(root,"gaze-host")).also { it.bindLibrary(library) }
    library.select("gaze","webgazer")
    check(host.gazeBinding() == ("webgazer" to ""))
    library.select("gaze","ext-remote-only")
    check(host.gazeBinding() == ("" to ""))


}
