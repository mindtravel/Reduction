package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopcommon.host.pluginHost

import com.mindtravel.reduction.plugin.device.desktopcapture.PenAnnotationAccess
import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolBinding
import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolExposure
import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.ToolGroup
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk

import com.mindtravel.reduction.runtime.loading.tool.CompanyToolPlugins

import com.mindtravel.reduction.runtime.workspace.objects



import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.plugin.DevicePlugin
import com.mindtravel.reduction.runtime.loading.plugin.DeviceTransportPlugin
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.tool.ToolEndpointSource
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.api.io.SavePolicy
import com.mindtravel.reduction.runtime.api.io.UserFile
import com.mindtravel.reduction.plugin.skill.PromptPack
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Install-wide tool switches and selections for exclusive plugin groups. */
internal class ToolPlugins(configDir: File, private val mcp: DesktopMcp? = null,
    private val search: com.mindtravel.reduction.app.desktopcommon.host.DesktopSearch? = null,
    private val readMikaEndpoint: () -> com.mindtravel.reduction.runtime.loading.tool.ToolEndpoint =
    { com.mindtravel.reduction.runtime.loading.tool.ToolEndpoint("", "") }) : CompanyToolPlugins {
    override val packages = com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages(configDir)
    private val file = File(configDir, "tool-plugins.json")
    private val configurationReceipts=com.mindtravel.reduction.runtime.loading.settings.PluginConfigurationReceipts(configDir,"native-plugin-overrides")
    init { if(File(configDir,"plugin-configuration-receipts/v1/native-plugin-overrides").isDirectory) nativeConfigurationLock {
        configurationReceipts.recover { if(file.isFile)file.readBytes() else null }
    } }

    /** One assembly path; the paired transport does not expose local classpath tools. */
    fun assistantTools(exposure: AssistantToolExposure): AssistantToolBinding {
        val installed = packages.installed().filter { it.kind == "tool" }
        val entries = if (exposure == AssistantToolExposure.PAIRED_PHONE) installed.sortedBy { it.id } else installed
        val tools = buildList {
            addAll(packages.tools(entries))
            if (exposure == AssistantToolExposure.LOCAL) {
                val signal = CancelSignal()
                addAll(nativeTools())
                addAll(mcpTools(signal,true).filter { permits(it.spec.name) })
                if (search?.enabled() == true && permits("web_search")) add(search.binding(signal).tool)
            }
        }
        return AssistantToolBinding(tools, entries.map { it.id to it.epoch })
    }

    /** Stores switches changed from their defaults. All plugins in older installations defaulted on. */
    private fun overrides(): Set<String> = overrideFile.read(file)

    fun bindLibrary(settings: com.mindtravel.reduction.plugin.standard.settings.LibrarySettings) {
        packages.bindLibrary(settings)
        settings.drainConfigurationDiagnostics()
    }
    fun configurationEvidence(request: JSONObject): JSONObject {
        val local=com.mindtravel.reduction.runtime.loading.settings.PluginConfigurationReceipts.businessEvidence(file.parentFile,request)
        return if(local.optBoolean("verified"))local else packages.preferences?.configurationEvidence(request) ?: local
    }
    @Synchronized fun publicCardPrivacy(): String = checkNotNull(packages.selected("public-card",defaults["public-card"]))

    /** A host-owned view of an enabled device transport. The route is data only; no secret is exposed. */
    fun pairingTransport(id: String): JSONObject? {
        if (!enabled(id, overrides())) return null
        val plugin = pluginHost.all(DeviceTransportPlugin::class.java).firstOrNull { it.id == id } ?: return null
        val transport = runCatching {
            plugin.transport(PluginContext(CancelSignal(), emptyMap()))
        }.getOrNull() ?: return null
        val endpoint = runCatching { transport.endpoint() }.getOrNull() ?: return null
        return JSONObject().put("transport", "tailscale").put("host", endpoint.host)
            .put("port", endpoint.port).put("user", endpoint.user)
            .apply { endpoint.hostKey?.let { put("hostKey", it) } }
    }

    fun broadcastGazeBinding(): Pair<String,String> = runCatching { gazeBinding() }.getOrElse {
        com.mindtravel.reduction.logging.diagnostics.Logs.add("无法核对眼动提供方，已停止采集")
        "" to ""
    }
    fun gazeBinding(): Pair<String,String> {
        val provider = packages.active("gaze")
        if (provider != null) return provider.id to provider.epoch
        val selected = packages.selected("gaze",defaults["gaze"])
        return selected.orEmpty().takeIf { plugins[it]?.optString("exclusiveGroup") == "gaze" }.orEmpty() to ""
    }

    private fun enabled(id: String, overrides: Set<String>): Boolean {
        if (!installed(id)) return false
        val plugin = plugins.getValue(id)
        if (plugin.optBoolean("builtIn")) return true
        // A grouped plugin is enabled exactly when its group selects it; the
        // selection lives in package preferences, not in the override list.
        val group = plugin.optString("exclusiveGroup")
        if (group == "harness") return id in overrides || packages.selected(group, defaults[group]) == id
        if (group.isNotEmpty()) return packages.selected(group, defaults[group]) == id
        val defaultOn = !plugins.getValue(id).optBoolean("optIn")
        return if (id in overrides) !defaultOn else defaultOn
    }

    override fun permits(tool: String): Boolean = owner[tool]?.let { enabled(it, overrides()) } ?: true

    private fun annotationEnabled(switches: Set<String>) = enabled("pen-input", switches) && enabled("pen-annotation", switches)

    fun annotationAccess(): PenAnnotationAccess {
        val switches = overrides()
        val enabled = annotationEnabled(switches)
        return PenAnnotationAccess(enabled, enabled && PEN_AUTO_START in switches)
    }

    fun annotationAvailable(): Boolean = annotationEnabled(overrides())

    private fun saveOverrides(switches: Set<String>) = nativeConfigurationLock {
        val document = overrideFile.encode(file, switches)
        val state = JSONObject(document.json.toString())
        val observed=com.mindtravel.reduction.runtime.loading.settings.PluginDiagnostics.configuration(
            com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current,"native-plugin-overrides","native_overrides",state)
        try { configurationReceipts.write(observed,"native_overrides",document.bytes,state,
            read={if(file.isFile)file.readBytes() else null}) { overrideFile.writeDocument(file,document) } }
        catch(failure:Throwable) { if(!observed.pendingRegistered)observed.configurationFailed("native_overrides",failure);throw failure }
    }
    private fun <T> nativeConfigurationLock(work: () -> T): T = synchronized(nativeReceiptLock) {
        file.parentFile.mkdirs()
        java.io.RandomAccessFile(File(file.parentFile,"native-plugin-settings.lock"),"rw").use { owner -> owner.channel.lock().use { work() } }
    }

    fun annotationInstructions(): String {
        check(annotationAvailable()) { "请在设置 → 插件中启用「屏幕圈画输入」和「圈画批注」" }
        return PromptPack.resource(plugins.getValue("pen-annotation").getString("resource")).body.also {
            check(it.isNotBlank()) { "圈画批注技能的指令为空" }
        }
    }

    fun nativeTools(): List<ChatTool> {
        return providers.values.filter { plugins[it.id]?.optBoolean("classpathProvider") == true }.flatMap { provider ->
            val context = PluginContext(CancelSignal(), mapOf(ToolEndpointSource::class.java to ToolEndpointSource(readMikaEndpoint)))
            val tools = provider.tools(context)
            val declared = plugins.getValue(provider.id).getJSONArray("tools")
            require(tools.map { it.spec.name }.sorted() == (0 until declared.length()).map(declared::getString).sorted()) {
                "插件工具声明与目录不一致：" + provider.id
            }
            tools.map(::guard)
        }
    }

    private fun installed(id: String): Boolean {
        val plugin = plugins.getValue(id)
        return if (plugin.has("mcp")) mcp?.installed?.invoke(id.removePrefix("mcp-")) == true
            else !plugin.optBoolean("classpathProvider") || id in providers
    }

    fun closeAccounts() { mcp?.accounts?.close() }
    fun localTurn() { mcp?.accounts?.foreground() }

    fun account(input:JSONObject):JSONObject {
        val id=input.getString("id")
        require(plugins[id]?.has("mcp")==true && installed(id))
        val action=input.getString("action")
        require(action in setOf("status","cancel","logout") || enabled(id,overrides()))
        require(id in setOf("mcp-xhs","mcp-outlook") || id=="mcp-rss" && action in setOf("check","status","cancel"))
        return requireNotNull(mcp?.accounts).action(id.removePrefix("mcp-"),action)
    }

    private fun mcpTools(signal: CancelSignal, interactive:Boolean): List<ChatTool> {
        val client = mcp ?: return emptyList()
        return plugins.flatMap { (id, plugin) ->
            val methods = plugin.optJSONObject("mcp") ?: return@flatMap emptyList()
            if (!installed(id)) return@flatMap emptyList()
            val names = plugin.getJSONArray("tools")
            (0 until names.length()).map { index ->
                val name = names.getString(index)
                guard(client.tool(id.removePrefix("mcp-"),name,methods.getJSONObject(name),signal,interactive) { permits(name) })
            }
        }
    }

    override fun mcpReadGroups(): Set<String> {
        if (mcp == null) return emptySet()
        val switches = overrides()
        return plugins.filter { (id, plugin) -> plugin.has("mcp") && enabled(id, switches) }
            .keys.mapTo(linkedSetOf()) { ToolGroup.id(CapabilityProvider.MCP, CapabilityRisk.READ, it.removePrefix("mcp-")) }
    }

    override fun registerNativeTools(catalog: CompanyToolCatalog) = registerNativeTools(catalog, CancelSignal())

    override fun registerNativeTools(catalog: CompanyToolCatalog, signal: CancelSignal) {
        for (tool in mcpTools(signal,catalog.interactive)) {
            val name = tool.spec.name
            catalog.registerHostedTool(tool, owner.getValue(name).removePrefix("mcp-"), true) { permits(name) }
        }
        for (tool in nativeTools()) {
            val name = tool.spec.name
            val provider = providers.getValue(owner.getValue(name))
            catalog.registerHostedTool(tool, provider.id, provider.repeatable(name)) { permits(name) }
        }
    }

    /** Native workers retain their tool list for a turn. Honour a switch changed during that turn. */
    fun guard(tool: ChatTool): ChatTool {
        val name = tool.spec.name
        require(name in owner)
        fun checkEnabled() {
            if (!permits(name)) throw ToolProblem("permission", "插件已停用：" + owner.getValue(name))
        }
        return object : ChatTool by tool, com.mindtravel.reduction.runtime.loading.tool.DiagnosticChatTool {
            override val diagnosticPluginId=owner.getValue(name)
            override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
            override fun executeWithOutcome(argumentsJson: String): ToolExecution = perform(argumentsJson,null)
            override fun executeWithDiagnostic(argumentsJson: String, diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan): ToolExecution = perform(argumentsJson,diagnostic)
            private fun perform(argumentsJson: String, diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?): ToolExecution {
                val pluginId=owner.getValue(name)
                val generation=com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages.digest(plugins.getValue(pluginId))
                val observed=com.mindtravel.reduction.runtime.loading.settings.PluginDiagnostics.runtime(
                    com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current,pluginId,generation,argumentsJson,parent=diagnostic)
                try {
                checkEnabled()
                return tool.executeWithOutcome(argumentsJson).also { checkEnabled(); observed.runtimeReturned(it.text,it.status.name.lowercase()) }
                } catch(failure: Throwable) { observed.runtimeFailed(failure); throw failure }
            }
        }
    }

    @Synchronized fun settings(input: JSONObject): JSONObject {
        val observed=if(input.length()>0) com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current?.span(
            "plugin-settings-"+java.util.UUID.randomUUID(),"plugin.settings.route") else null
        observed?.event("trace.started",JSONObject().put("profile","system").put("profileVersion",2)
            .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false)))
        observed?.event("plugin.settings.requested",JSONObject().put("input",input))
        return try {
            val result=settingsState(input)
            observed?.event("plugin.settings.returned",JSONObject().put("result",result),"returned")
            result
        } catch(failure: Throwable) { observed?.failure("plugin.settings.failed",failure); throw failure }
    }

    private fun settingsState(input: JSONObject): JSONObject {
        val overrides = overrides().toMutableSet()
        if (input.has("autoStart")) {
            require(input.keySet() == setOf("id","autoStart") && input.get("id") == "pen-input" && input.get("autoStart") is Boolean)
            if (input.getBoolean("autoStart")) {
                require(annotationEnabled(overrides)) { "请先启用「屏幕圈画输入」和「圈画批注」" }
                overrides.add(PEN_AUTO_START)
            } else overrides.remove(PEN_AUTO_START)
            saveOverrides(overrides)
        } else if (input.optString("id") == "builtin-harness") {
            require(input.keySet() == setOf("id","enabled") && input.get("enabled") == true)
            packages.preferences?.select("harness","builtin")
            packages.clearGroup("harness")
        } else if (input.has("action") || input.optString("id").startsWith("ext-")) {
            packages.manage(input,::supports)
        } else if (input.length() > 0) {
            require(input.keySet() == setOf("id", "enabled") && input.get("enabled") is Boolean)
            val id = input.getString("id")
            val plugin = requireNotNull(plugins[id]) { "未知插件" }
            require(!plugin.optBoolean("builtIn")) { "基础插件随应用启用" }
            require(installed(id)) { "插件包尚未安装：$id" }
            val group = plugin.optString("exclusiveGroup")
            val enabled = input.getBoolean("enabled")
            if (group == "harness") {
                // The builtin harness keeps running the workspace; an optional side harness
                // is an extra tool, so it is tracked as an override, not a replacement.
                val defaultOn = !plugin.optBoolean("optIn")
                if (enabled == defaultOn) overrides.remove(id) else overrides.add(id)
                saveOverrides(overrides)
            } else if (group.isNotEmpty()) {
                require(enabled || group !in defaults) { "请选择一项公开导出隐私规则" }
                val current = packages.selected(group,defaults[group])
                if (enabled && packages.active(group) != null) packages.clearGroup(group)
                if (enabled || current == id) packages.preferences?.select(group,if (enabled) id else null)
            } else {
                val defaultOn = !plugin.optBoolean("optIn")
                if (enabled == defaultOn) overrides.remove(id) else overrides.add(id)
                if (!enabled && (id == "pen-input" || id == "pen-annotation")) overrides.remove(PEN_AUTO_START)
                saveOverrides(overrides)
                if (plugin.has("mcp")) mcp?.accounts?.invalidate(id.removePrefix("mcp-"))
            }
        }
        val installedPackages = packages.summaries(::supports)
        return JSONObject().put("plugins", JSONArray(plugins.filterKeys(::installed).map { (id, item) ->
            val group = item.optString("exclusiveGroup")
            val enabled = if (group.isEmpty()) enabled(id, overrides) else packages.selected(group,defaults[group]) == id
            JSONObject(item.toString()).put("enabled", enabled).apply {
                if (id == "pen-input") put("autoStart", PEN_AUTO_START in overrides && annotationEnabled(overrides))
            }
        } + installedPackages + if (installedPackages.any { it.optString("kind") == "harness" } || packages.preferences?.selection("harness")?.startsWith("ext-") == true) {
            listOf(JSONObject().put("id","builtin-harness").put("kind","harness").put("name","内置 Harness")
                .put("mark","H").put("description","使用内置模型与工具循环执行工作区节点。")
                .put("exclusiveGroup","harness").put("tools",JSONArray()).put("requiredSelection",true)
                .put("enabled", packages.selected("harness","builtin") == "builtin"))
        } else emptyList()))
    }

    private fun supports(manifest: JSONObject) = manifest.getString("kind") != "model" &&
        manifest.getJSONObject("provider").optString("type") !in setOf("microphone","reminder")

    companion object {
        private val nativeReceiptLock=Any()
        // A local opt-in stored atomically with the two plugin switches. Older settings have no entry.
        private const val PEN_AUTO_START = "pen-input:m6-auto-start"

        // The file is a bare JSON array of ids, as every release has written it.
        private val overrideFile = UserFile<Set<String>>(
            name = "tool-plugins.json",
            writes = 1,
            reads = 1..1,
            default = { emptySet() },
            parse = { json ->
                val values = json.optJSONArray("overrides") ?: JSONArray()
                val ids = linkedSetOf<String>()
                for (index in 0 until values.length()) {
                    val id = values.opt(index) as? String
                    if (id == null) {
                        com.mindtravel.reduction.logging.diagnostics.Logs.add("tool-plugins.json：条目 $index 无法读取，已跳过")
                    } else ids += id
                }
                ids
            },
            render = { switches -> JSONObject().put("overrides", JSONArray(switches.sorted())) },
            legacyDocument = { text ->
                runCatching { JSONObject().put("overrides", JSONArray(text)) }.getOrNull()
            },
            legacyText = { it.getJSONArray("overrides").toString() },
            onUnreadableSave = SavePolicy.BackupThenOverwrite,
            report = { com.mindtravel.reduction.logging.diagnostics.Logs.add(it) }
        )

        private val providers by lazy {
            pluginHost.all(DevicePlugin::class.java).filter { it.tools.isNotEmpty() }.associateBy { it.id }
        }
        private val plugins by lazy {
            buildMap {
                for (kind in listOf("tool", "device", "skill", "privacy", "harness")) {
                    val text = pluginHost.catalog(kind) ?: checkNotNull(
                        ToolPlugins::class.java.getResourceAsStream("/plugins/$kind-catalog.json"))
                        .bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val catalog = JSONArray(text)
                    for (item in catalog.objects()) {
                        val id = item.getString("id")
                        require(put(id, item.put("kind",kind).put("tools",item.optJSONArray("tools") ?: JSONArray())) == null) {
                            "重复插件：$id"
                        }
                    }
                }
            }
        }
        private val defaults by lazy {
            buildMap {
                for ((id, plugin) in plugins) {
                    if (!plugin.optBoolean("default")) continue
                    val group = plugin.getString("exclusiveGroup")
                    require(group.isNotBlank() && put(group, id) == null) { "插件默认组选项无效：$group" }
                }
            }
        }
        private val owner by lazy {
            buildMap<String, String> {
                for ((id, plugin) in plugins) {
                    val tools = plugin.getJSONArray("tools")
                    for (index in 0 until tools.length()) require(put(tools.getString(index), id) == null)
                }
            }
        }
    }
}
