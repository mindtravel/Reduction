package com.mindtravel.reduction.core.settings

import com.mindtravel.reduction.personal.PersonalStore
import com.mindtravel.reduction.personal.PersonalTransaction
import org.json.JSONObject

/** The personal library owns portable choices. Credentials, endpoints, grants and device bindings belong to the host. */
class LibrarySettings(private val store: PersonalStore,
    private val diagnosticLog: () -> com.mindtravel.reduction.diagnostics.DiagnosticLog? = { com.mindtravel.reduction.diagnostics.DiagnosticLog.current },
    private val configurationBoundary: (String) -> Unit = {}) : CapabilityPackagePreferences {
    init { drainConfigurationDiagnostics() }
    private fun values(settings: AppSettings): Map<String, String> = buildMap {
        put("assistant.name", settings.assistantName)
        put("wake.phrase", settings.wakePhrase)
        put("voice.id", settings.voice)
        put("voice.autoSpeak", settings.autoSpeak.toString())
        put("prompt.library", settings.promptLibrary.portableText())
        for ((name, role) in listOf("assistant" to settings.roleModels.assistant, "chief" to settings.roleModels.chief, "staff" to settings.roleModels.staff)) {
            put("model.$name.profile", role.plugin)
            role.apis.forEach { (id, api) -> put("model.$name.name.$id", api.model) }
        }
    }

    private val portableFields = setOf("assistantName", "wakePhrase", "voice", "autoSpeak", "promptLibrary")
    private val deviceRecord = "settings.device.v1"
    private val mikaDeviceRecord = "settings.device.mika.v1"

    fun hasDeviceSettings(): Boolean = store.transaction { meta(deviceRecord) != null }

    fun hasMikaDeviceSettings(): Boolean = store.transaction { meta(mikaDeviceRecord) != null }

    fun loadMikaDeviceSettings(cipher: SettingsCipher): String? = store.transaction {
        meta(mikaDeviceRecord)?.let(cipher::open)
    }

    fun saveMikaDeviceSettings(cipher: SettingsCipher, value: String?) = store.transaction {
        setMeta(mikaDeviceRecord, value?.let(cipher::seal))
    }

    private fun device(settings: AppSettings): JSONObject = settings.toJson().apply {
        portableFields.forEach(::remove)
        val roles = getJSONObject("roleModels")
        for (name in listOf("assistant", "chief", "staff")) {
            val role = roles.getJSONObject(name)
            role.remove("plugin")
            role.keys().asSequence().toList().forEach { role.getJSONObject(it).remove("model") }
        }
    }

    private fun decode(raw: String?): AppSettings {
        if (raw == null) return AppSettings()
        val local = JSONObject(raw)
        val all = AppSettings().toJson()
        require(local.keys().asSequence().toSet() == all.keys().asSequence().toSet() - portableFields) {
            "本机设置字段与当前格式不符"
        }
        val roles = local.getJSONObject("roleModels")
        require(roles.keys().asSequence().toSet() == setOf("assistant", "chief", "staff"))
        for (name in listOf("assistant", "chief", "staff")) {
            val role = roles.getJSONObject(name)
            require(!role.has("plugin"))
            val defaults = all.getJSONObject("roleModels").getJSONObject(name)
            for (id in role.keys().asSequence().toList()) {
                val api = role.getJSONObject(id)
                require(!api.has("model"))
                api.put("model", defaults.optJSONObject(id)?.optString("model").orEmpty())
            }
            role.put("plugin", defaults.getString("plugin"))
        }
        local.keys().forEach { all.put(it, local.get(it)) }
        return AppSettings.fromJson(all.toString())
    }

    private fun overlay(local: AppSettings, prefs: Map<String, String>): AppSettings {
        if (prefs.isEmpty()) return local
        fun role(name: String, current: RoleModelProfile): RoleModelProfile {
            val prefix = "model.$name.name."
            val apis = current.apis.toMutableMap()
            for ((key, value) in prefs) if (key.startsWith(prefix)) {
                val id = key.removePrefix(prefix)
                apis[id] = (apis[id] ?: ModelApi()).copy(model = value)
            }
            return current.copy(plugin = prefs["model.$name.profile"] ?: current.plugin, apis = apis)
        }
        with(local.roleModels) {
            return local.copy(assistantName = prefs["assistant.name"] ?: local.assistantName,
                wakePhrase = prefs["wake.phrase"] ?: local.wakePhrase, voice = prefs["voice.id"] ?: local.voice,
                autoSpeak = prefs["voice.autoSpeak"]?.toBooleanStrict() ?: local.autoSpeak,
                promptLibrary = prefs["prompt.library"]?.let(PromptLibrary::fromPortable) ?: local.promptLibrary,
                roleModels = RoleModels(role("assistant",assistant), role("chief",chief), role("staff",staff)))
        }
    }

    fun load(cipher: SettingsCipher): AppSettings = store.transaction {
        overlay(decode(meta(deviceRecord)?.let(cipher::open)), preferences().portable)
    }

    /** Device ciphertext and portable choices have the same SQLite commit point. */
    fun save(cipher: SettingsCipher, proposed: AppSettings, original: AppSettings) = store.transaction {
        val prefs = preferences()
        val current = overlay(decode(meta(deviceRecord)?.let(cipher::open)), prefs.portable)
        val next = SettingsEdit.between(original, proposed).resolve(current)
        persistSettings(cipher, next)
    }

    /** Explicit desktop import preserves the effective settings of a host that used the portable overlay. */
    fun importLegacy(cipher: SettingsCipher, saved: AppSettings): Boolean = store.transaction {
        if (meta(deviceRecord) != null) return@transaction false
        persistSettings(cipher, overlay(saved, preferences().portable))
        true
    }

    private fun PersonalTransaction.persistSettings(cipher: SettingsCipher, next: AppSettings) {
        val prefs = preferences()
        val encrypted = cipher.seal(device(next).toString())
        setPreferences(prefs.copy(portable = prefs.portable + values(next)))
        setMeta(deviceRecord, encrypted)
    }

    override fun selection(group: String): String? = store.preferences().portable["provider.$group"]

    /** A catalog entry carries an installable declaration. Local approval and its execution epoch are never copied. */
    override fun rememberPackage(manifest: JSONObject) {
        CapabilityPackages.validate(manifest)
        val key = "package." + manifest.getString("id")
        store.transaction {
            val prefs = preferences()
            val prior = prefs.portable[key]?.let(::JSONObject)
            val version = manifest.getInt("version")
            if (prior != null && prior.getInt("version") >= version) {
                require(prior.getInt("version") != version || CapabilityPackages.digest(prior) == CapabilityPackages.digest(manifest)) {
                    "个人库中同版本扩展包的内容不同"
                }
                return@transaction
            }
            setPreferences(prefs.copy(portable = prefs.portable + (key to manifest.toString())))
        }
    }

    override fun sharedPackages(): List<JSONObject> = store.preferences().portable.filterKeys { it.startsWith("package.") }
        .toSortedMap().values.map { JSONObject(it) }

    override fun forgetPackage(id: String) = store.transaction {
        require(CapabilityPackages.idPattern.matches(id))
        val prefs = preferences()
        if ("package.$id" in prefs.portable) setPreferences(prefs.copy(portable = prefs.portable - "package.$id"))
    }

    override fun select(group: String, id: String?) {
        val log=diagnosticLog()
        val action="select_provider"
        val observed=PluginDiagnostics.configuration(log,group,action,JSONObject().put("group",group).put("selectedId",id.orEmpty()))
        val operation=observed.operationId
        try {
            store.transaction {
                val prefs=preferences()
                val before=JSONObject(prefs.portable.filterKeys { it.startsWith("provider.") })
                val values=prefs.portable + ("provider.$group" to id.orEmpty())
                val target=JSONObject(values.filterKeys { it.startsWith("provider.") })
                val intent=JSONObject().put("formatVersion",1).put("storeId","provider-selections").put("operationId",operation)
                    .put("identity",group).put("action",action).put("selectionGroup",group).put("selectedId",id.orEmpty())
                    .put("previousSha256",configurationHash(before)).put("configurationSha256",configurationHash(target))
                    .put("preparedAtUtc",java.time.Instant.now().toString())
                check(meta("plugin.configuration.receipt.v1.$operation")==null)
                setMeta("plugin.configuration.pending.v1.$operation",intent.toString())
                configurationBoundary("pending")
                if(values!=prefs.portable)setPreferences(prefs.copy(portable=values))
                val actual=JSONObject(preferences().portable.filterKeys { it.startsWith("provider.") })
                check(configurationHash(actual)==intent.getString("configurationSha256"))
                val receipt=JSONObject(intent.toString()).put("readbackAtUtc",java.time.Instant.now().toString())
                    .put("readbackSha256",configurationHash(actual)).put("committedReadback",true)
                    .put("observation","same_transaction_configuration_and_receipt")
                setMeta("plugin.configuration.receipt.v1.$operation",receipt.toString())
                val reference=JSONObject().put("kind","plugin_configuration_library_receipt").put("formatVersion",1)
                    .put("storeId","provider-selections").put("operationId",operation).put("receiptDigest",configurationHash(receipt))
                val metadata=observed.metadata(action,actual)
                val prepared=observed.savedEvent(action,actual,receipt,reference)
                if(prepared!=null) {
                    val events=org.json.JSONArray(metadata.getJSONArray("requests").toString()).put(prepared)
                    val outbox=JSONObject(meta("plugin.configuration.outbox.v1") ?: "{}")
                    outbox.put(operation,events);setMeta("plugin.configuration.outbox.v1",outbox.toString())
                    setMeta("plugin.configuration.delivery.v1.$operation",prepared.toString())
                }
                configurationBoundary("before_commit")
            }
            configurationBoundary("after_commit")
            drainConfigurationDiagnostics(log)
        } catch(failure:Exception) { observed.configurationFailed(action,failure); throw failure }
    }

    fun drainConfigurationDiagnostics(log: com.mindtravel.reduction.diagnostics.DiagnosticLog? = diagnosticLog()): Int {
        if(log==null)return 0
        return try {
            val pending=store.transaction { JSONObject(meta("plugin.configuration.outbox.v1") ?: "{}") };var sent=0
            for(operation in pending.keys()) {
                val events=pending.getJSONArray(operation)
                if((0 until events.length()).any { log.publish(events.getJSONObject(it))==null })break
                configurationBoundary("published")
                store.transaction {
                    val current=JSONObject(meta("plugin.configuration.outbox.v1") ?: "{}")
                    if(current.optJSONArray(operation)?.similar(events)==true) { current.remove(operation);setMeta("plugin.configuration.outbox.v1",current.toString()) }
                };sent++
            };sent
        } catch(_:Exception) { 0 }
    }
    override fun configurationEvidence(request: JSONObject): JSONObject = runCatching { store.transaction {
        val data=request.getJSONObject("data");val reference=data.getJSONObject("businessReceipt")
        check(request.getString("eventType")=="plugin.configuration.saved" && reference.getString("kind")=="plugin_configuration_library_receipt")
        val operation=reference.getString("operationId")
        check(java.util.UUID.fromString(operation).toString()==operation)
        val receipt=JSONObject(checkNotNull(meta("plugin.configuration.receipt.v1.$operation")))
        val delivery=JSONObject(checkNotNull(meta("plugin.configuration.delivery.v1.$operation")))
        check(configurationHash(receipt)==reference.getString("receiptDigest"))
        check(receipt.getBoolean("committedReadback") && receipt.getString("configurationSha256")==data.getString("configurationSha256"))
        check(receipt.getString("readbackSha256")==receipt.getString("configurationSha256"))
        check(request.getJSONObject("businessRefs").getString("operationId")==operation)
        check(delivery.getString("eventId")==request.getString("eventId") && delivery.getJSONObject("dataRef").getString("sha256")==request.getJSONObject("dataRef").getString("sha256"))
        JSONObject().put("verified",true).put("evidence",JSONObject(receipt.toString()).put("source","immutable_personal_transaction_receipt").put("historicalVersion",true))
    } }.getOrElse { JSONObject().put("verified",false).put("reason",it.javaClass.simpleName) }
    private fun configurationHash(value: JSONObject)=PluginConfigurationReceipts.digest(PluginConfigurationReceipts.canonical(value).toByteArray(Charsets.UTF_8))

}
