package com.mindtravel.reduction.runtime.loading.settings

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan

import com.mindtravel.reduction.runtime.api.services.InstalledModelPackages

import com.mindtravel.reduction.runtime.api.io.installFrom
import com.mindtravel.reduction.runtime.api.io.readTextIfPresent
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/** Version-one packages contain data, interpreted only by their declared host capability. */
class CapabilityPackages(private val directory: File,
    private val diagnosticLog: () -> com.mindtravel.reduction.logging.diagnostics.DiagnosticLog? = { com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current }) : InstalledModelPackages {
    data class Entry(val manifest: JSONObject, val enabled: Boolean, val epoch: String) {
        val id get() = manifest.getString("id")
        val kind get() = manifest.getString("kind")
        val version get() = manifest.getInt("version")
        val provider get() = manifest.getJSONObject("provider")
        val group get() = when (kind) {
            "device" -> provider.getString("type")
            "privacy" -> "public-card"
            "harness" -> "harness"
            else -> null
        }

        fun summary() = JSONObject().put("id",id).put("kind",kind).put("version",version).put("manifestDigest",digest(manifest))
            .put("name",manifest.getString("name")).put("description",manifest.getString("description"))
            .put("mark",manifest.getString("name").take(2)).put("package",true).put("enabled",enabled).put("locallyEnabled",enabled)
            .put("tools",JSONArray(if (kind == "tool") listOf(provider.getString("tool")) else emptyList()))
            .apply {
                group?.let { put("exclusiveGroup",it) }
                if (group == "gaze") put("deviceProvider","wasm-gaze").put("epoch",epoch)
                if (kind == "model") put("modelProvider",modelProvider())
            }

        fun modelProvider() = JSONObject().put("id",id).put("adapter","completions")
            .put("credential","openai-host").put("profiles",JSONArray().put(JSONObject()
                .put("id",id).put("label",manifest.getString("name"))))
    }

    private val file = File(directory, "capability-packages-v1.json")
    private val configurationReceipts=PluginConfigurationReceipts(directory,"capability-packages",diagnosticLog)
    init {
        if(File(directory,"plugin-configuration-receipts/v1/capability-packages").isDirectory) synchronized(lock) {
            RandomAccessFile(File(directory,"capability-packages.lock"),"rw").use { handle -> handle.channel.lock().use {
                configurationReceipts.recover { if(file.isFile) file.readBytes() else null }
            } }
        }
    }
    private fun state() = file.readTextIfPresent()?.let(::JSONObject) ?: JSONObject()
    private fun entry(item: JSONObject) = Entry(item.getJSONObject("manifest"),item.getBoolean("enabled"),item.getString("epoch"))
    private fun entries(state: JSONObject) = state.keys().asSequence().map { entry(state.getJSONObject(it)) }.toList()
    override fun installedModels() = installed().filter { it.kind == "model" }.map {
        InstalledModelPackages.Model(it.id, it.provider.getString("adapter"), it.enabled, it.epoch)
    }
    override fun currentModel(model: InstalledModelPackages.Model): Boolean = installed().singleOrNull {
        it.kind == "model" && it.id == model.id && it.epoch == model.epoch
    }?.let(::isCurrent) == true

    fun installed() = entries(state())
    @Volatile var preferences: CapabilityPackagePreferences? = null
        private set
    fun bindLibrary(settings: CapabilityPackagePreferences) {
        preferences = settings
    }
    fun selected(group: String, fallback: String?): String? {
        val shared = preferences?.selection(group)
        if (shared != null) return shared.takeIf(String::isNotEmpty) ?: if (group == "gaze") null else fallback
        return installed().singleOrNull { it.enabled && it.group == group }?.id ?: fallback
    }
    fun active(group: String): Entry? {
        val enabled = installed().singleOrNull { it.enabled && it.group == group } ?: return null
        val shared = preferences?.selection(group)
        return enabled.takeIf { shared == null || shared == it.id }
    }
    fun requireActive(group: String): Entry? {
        val entry = active(group)
        val chosen = preferences?.selection(group).orEmpty()
        check(chosen.isEmpty() || chosen == entry?.id ||
            (!idPattern.matches(chosen) && (group != "harness" || chosen == "builtin"))) { "此设备尚未安装并启用所选提供方：" + chosen }
        return entry
    }
    fun isCurrent(e: Entry): Boolean {
        val group = e.group
        if (group != null && active(group)?.epoch != e.epoch) return false
        return state().optJSONObject(e.id)?.let { it.getBoolean("enabled") && it.getString("epoch") == e.epoch } == true
    }
    private fun sharePending() {
        val library = preferences ?: return
        val saved = state()
        for (id in saved.keys()) {
            val row = saved.getJSONObject(id)
            if (!row.optBoolean("sharePending")) continue
            val manifest = row.getJSONObject("manifest")
            val peer = shared()[id]
            if (peer != null && peer.getInt("version") == manifest.getInt("version") && digest(peer) != digest(manifest)) continue
            library.rememberPackage(manifest)
            change { current ->
                val stored = current.optJSONObject(id)
                if (stored?.getJSONObject("manifest")?.getInt("version") == manifest.getInt("version")) stored.remove("sharePending")
            }
        }
    }

    private fun shared(): Map<String,JSONObject> = preferences?.sharedPackages().orEmpty().mapNotNull { manifest ->
        runCatching { validate(manifest); manifest.getString("id") to manifest }.getOrNull()
    }.toMap()

    fun summaries(supported: (JSONObject) -> Boolean = { true }): List<JSONObject> {
        sharePending()
        val entries = installed()
        val choices = entries.mapNotNull { it.group }.distinct().associateWith { preferences?.selection(it) }
        val local = entries.associateBy { it.id }
        val shared = shared()
        return (local.keys + shared.keys).map { id ->
            val copy = shared[id]
            val entry = local[id] ?: Entry(checkNotNull(copy),false,"")
            entry.summary().apply {
                val choice = choices[entry.group]
                if (choice != null) put("enabled",entry.enabled && choice == entry.id)
                put("sharedOnly",id !in local)
                if (copy != null) {
                    put("libraryVersion",copy.getInt("version")).put("libraryDigest",digest(copy))
                    put("supported",supported(copy))
                    if (id in local && copy.getInt("version") == entry.version && digest(copy) != digest(entry.manifest)) put("versionConflict",true)
                }
            }
        }
    }

    // Serialise the complete read/modify/replace transaction, including callers in native workers.
    private fun change(action: String = "registry_update", identity: String = "capability-packages", input: JSONObject = JSONObject(), edit: (JSONObject) -> Unit) = synchronized(lock) {
        val observed = PluginDiagnostics.configuration(diagnosticLog(),identity,action,input)
        try {
        directory.mkdirs()
        RandomAccessFile(File(directory,"capability-packages.lock"),"rw").use { handle ->
            handle.channel.lock().use {
                val state = state()
                edit(state)
                val bytes = state.toString().toByteArray()
                require(bytes.size <= 2 * 1024 * 1024) { "扩展包总量超过上限" }
                configurationReceipts.write(observed,action,bytes,JSONObject(state.toString()),
                    read={ if(file.isFile)file.readBytes() else null }) {
                    val temp = File.createTempFile("capability-", ".tmp", directory)
                    try {
                        temp.outputStream().use { out -> out.write(bytes); out.fd.sync() }
                        file.installFrom(temp)
                    } finally { temp.delete() }
                }
            }
        }
        } catch (failure: Throwable) { if(!observed.pendingRegistered) observed.configurationFailed(action,failure); throw failure }
    }

    fun install(raw: JSONObject, update: Boolean) = change(if(update) "update" else "install",raw.optString("id","invalid-package"),raw) { state ->
        val manifest = JSONObject(raw.toString())
        validate(manifest)
        val id = manifest.getString("id")
        val prior = state.optJSONObject(id)?.let(::entry)
        require(update == (prior != null)) { if (update) "扩展包尚未安装" else "扩展包已经安装" }
        val next = Entry(manifest,false,"")
        if (prior != null) require(next.kind == prior.kind && next.group == prior.group && next.version > prior.version) { "更新须保留能力类型并提高版本号" }
        require(prior != null || state.length() < 64) { "扩展包数量超过上限" }
        state.put(id,JSONObject().put("manifest",manifest).put("enabled",false).put("epoch",UUID.randomUUID().toString())
            .put("sharePending",true))
    }

    fun uninstall(id: String) = change("uninstall",id) { require(it.remove(id) != null) { "扩展包尚未安装" } }
    fun enable(id: String, value: Boolean, expectedDigest: String? = null) = change("enable",id,JSONObject().put("enabled",value)) { state ->
        val item = state.getJSONObject(id)
        if (expectedDigest != null) require(digest(item.getJSONObject("manifest")) == expectedDigest) { "扩展包已变化，请重新核对版本" }
        val group = entry(item).group
        if (value && group != null) entries(state).filter { it.group == group && it.id != id && it.enabled }
            .forEach { setEnabled(state.getJSONObject(it.id), false) }
        if (item.getBoolean("enabled") != value) setEnabled(item,value)
    }
    fun clearGroup(group: String) = change("clear_group",group) { state ->
        entries(state).filter { it.group == group && it.enabled }.forEach { setEnabled(state.getJSONObject(it.id),false) }
    }
    private fun setEnabled(item: JSONObject, value: Boolean) { item.put("enabled",value).put("epoch",UUID.randomUUID().toString()) }

    fun manage(input: JSONObject, supported: (JSONObject) -> Boolean = { true }) {
        val keys = input.keys().asSequence().toSet()
        val action = input.optString("action")
        val id = input.optString("id")
        val before = installed().firstOrNull { it.id == id }
        when (action) {
            "install","update" -> {
                require(keys == setOf("action","manifest"))
                val manifest = input.getJSONObject("manifest")
                validate(manifest)
                require(supported(manifest)) { "此设备不支持这个提供方" }
                val prior = shared()[manifest.getString("id")]
                require(prior == null || prior.getInt("version") != manifest.getInt("version") || digest(prior) == digest(manifest)) {
                    "个人库中已有相同 ID 和版本、内容不同的扩展包"
                }
                install(manifest, action == "update")
            }
            "install-shared","update-shared","forget-shared" -> {
                require(keys == setOf("action","id","version","digest"))
                val manifest = checkNotNull(shared()[id]) { "个人库中没有此扩展包" }
                require(manifest.getInt("version") == input.getInt("version") && digest(manifest) == input.getString("digest")) { "个人库中的扩展包已变化，请刷新" }
                if (action == "forget-shared") {
                    change { it.optJSONObject(id)?.remove("sharePending") }
                    checkNotNull(preferences).forgetPackage(id)
                    return
                }
                require(supported(manifest)) { "此设备不支持这个提供方" }
                install(manifest,action == "update-shared")
            }
            "uninstall" -> { require(keys == setOf("action","id")); uninstall(input.getString("id")) }
            "" -> {
                require(keys in setOf(setOf("enabled","id"),setOf("enabled","id","manifestDigest")) && input.get("enabled") is Boolean)
                enable(input.getString("id"),input.getBoolean("enabled"),if (input.has("manifestDigest")) input.getString("manifestDigest") else null)
            }
            else -> error("未知扩展包操作")
        }
        sharePending()
        if (before?.group != null && action.isEmpty() && input.getBoolean("enabled")) {
            preferences?.select(checkNotNull(before.group),id)
        }
    }

    /** Record one call against the generation captured in this package binding. */
    fun observeInvocation(entry: Entry, input: String, parent: DiagnosticSpan?, scope: String = "synchronous_tool_invocation") =
        PluginDiagnostics.runtime(diagnosticLog(), entry.id, entry.epoch, input, parent, scope)

    fun tools(entries: List<Entry> = installed().filter { it.enabled }): List<ChatTool> = entries.filter { it.kind == "tool" }.map { e ->
        object : com.mindtravel.reduction.runtime.loading.tool.DiagnosticChatTool {
            override val diagnosticPluginId=e.id
            override val spec = ToolSpec(e.provider.getString("tool"),e.manifest.getString("description"),"text","输入文本")
            override fun execute(argumentsJson: String): String = perform(argumentsJson,null)
            override fun executeWithDiagnostic(argumentsJson: String, diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan) =
                com.mindtravel.reduction.runtime.loading.tool.ToolExecution(perform(argumentsJson,diagnostic))
            private fun perform(argumentsJson: String, diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?): String {
                val observed=observeInvocation(e, argumentsJson, diagnostic)
                try {
                if (!isCurrent(e)) throw com.mindtravel.reduction.runtime.loading.tool.ToolProblem("permission", "工具包已停用或更换")
                val input = JSONObject(argumentsJson).getString("text")
                require(input.length <= 64000)
                val text = e.provider.optJSONArray("operations")?.let { transform(input,it) } ?: input
                return (e.provider.getString("before") + text + e.provider.getString("after")).also { observed.runtimeReturned(it,"ok") }
                } catch(failure: Throwable) { observed.runtimeFailed(failure); throw failure }
            }
        }
    }

    companion object {
        private val lock = Any()
        val idPattern = InstalledModelPackages.idPattern
        private fun JSONObject.exact(vararg names: String) = require(keys().asSequence().toSet() == names.toSet()) { "扩展包字段不匹配" }
        private fun JSONObject.string(key: String,max: Int) = (get(key) as? String)?.takeIf { it.length <= max } ?: error("扩展包文本字段无效")
        private fun JSONObject.number(key: String,range: IntRange) { val n=get(key); require(n is Int && n in range) { "扩展包数值字段无效" } }

        private fun transform(input: String, operations: JSONArray): String {
            var text = input
            for (i in 0 until operations.length()) {
                val op = operations.getJSONObject(i)
                text = when (op.getString("op")) {
                    "trim" -> text.trim()
                    "uppercase" -> text.uppercase(java.util.Locale.ROOT)
                    "lowercase" -> text.lowercase(java.util.Locale.ROOT)
                    "sha256" -> java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
                    "field" -> JSONObject(text).getString(op.getString("key"))
                    "replace" -> {
                        val from = op.getString("from")
                        val to = op.getString("to")
                        if (to.length > from.length) {
                            var cursor = 0
                            var size = text.length
                            while (true) {
                                val at = text.indexOf(from,cursor)
                                if (at < 0) break
                                size += to.length - from.length
                                require(size <= 64000) { "工具输出超过上限" }
                                cursor = at + from.length
                            }
                        }
                        text.replace(from,to)
                    }
                    else -> error("未知工具操作")
                }
                require(text.length <= 64000)
            }
            return text
        }

        fun digest(manifest: JSONObject): String {
            fun canonical(value: Any): String = when (value) {
                is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{","}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
                is JSONArray -> (0 until value.length()).joinToString(",","[","]") { canonical(value.get(it)) }
                is String -> JSONObject.quote(value)
                is Number -> java.math.BigDecimal(value.toString()).stripTrailingZeros().toString()
                else -> value.toString()
            }
            return java.security.MessageDigest.getInstance("SHA-256").digest(canonical(manifest).toByteArray()).joinToString("") { "%02x".format(it) }
        }

        fun validate(m: JSONObject) {
            require(m.toString().toByteArray().size <= 48 * 1024) { "单个扩展包最大为 48 KiB" }
            m.exact("apiVersion","id","version","kind","name","description","provider")
            m.number("apiVersion",1..1); m.number("version",1..Int.MAX_VALUE)
            val id=m.string("id",45)
            require(idPattern.matches(id)) { "扩展包 ID 须使用 ext- 前缀" }
            require(m.string("name",80).isNotBlank() && m.string("description",600).isNotBlank())
            val p=m.getJSONObject("provider")
            when (m.string("kind",10)) {
                "model" -> { p.exact("adapter"); require(p.getString("adapter") == "completions") }
                "privacy" -> {
                    p.exact("redact")
                    val words=p.getJSONArray("redact")
                    require(words.length() in 1..64 && (0 until words.length()).all { ((words.get(it) as? String)?.length ?: 0) in 1..200 })
                }
                "tool" -> {
                    if (p.has("operations")) {
                        p.exact("tool","before","after","operations")
                        val ops = p.getJSONArray("operations")
                        require(ops.length() in 1..24)
                        for (i in 0 until ops.length()) {
                            val op = ops.getJSONObject(i)
                            when (op.getString("op")) {
                                "trim","uppercase","lowercase","sha256" -> op.exact("op")
                                "field" -> { op.exact("op","key"); require(op.string("key",128).isNotEmpty()) }
                                "replace" -> { op.exact("op","from","to"); require(op.string("from",256).isNotEmpty()); op.string("to",256) }
                                else -> error("未知工具操作")
                            }
                        }
                    } else p.exact("tool","before","after")
                    require(p.getString("tool") == id.replace('-','_'))
                    p.string("before",1024); p.string("after",1024)
                }
                "harness" -> {
                    p.exact("steps","result")
                    val steps=p.getJSONArray("steps")
                    for (i in 0 until steps.length()) {
                        val step=steps.getJSONObject(i)
                        step.exact("tool","arguments")
                        require(step.getString("tool").matches(Regex("[a-z][a-z0-9_]{0,63}")))
                        step.getJSONObject("arguments")
                    }
                    require(p.getString("result") in setOf("assignment","lastTool","model"))
                    if (p.getString("result") == "lastTool") require(steps.length() > 0)
                }
                "device" -> when (p.getString("type")) {
                    "gaze" -> {
                        p.exact("type","wasm")
                        val bytes=java.util.Base64.getDecoder().decode(p.getString("wasm"))
                        require(bytes.size in 8..32768 && bytes.take(8) == listOf<Byte>(0,97,115,109,1,0,0,0)) { "无效的眼动 WASM 模块" }
                    }
                    "microphone" -> { p.exact("type","route"); require(p.getString("route") in setOf("DEFAULT","BUILT_IN","RECOGNITION","COMMUNICATION")) }
                    "reminder" -> { p.exact("type","hour","minute"); p.number("hour",0..23); p.number("minute",0..59) }
                    else -> error("未知设备接口")
                }
                else -> error("未知能力类型")
            }
        }
    }
}
