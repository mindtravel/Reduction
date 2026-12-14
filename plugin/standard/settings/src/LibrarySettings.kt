package com.mindtravel.reduction.plugin.standard.settings

import com.mindtravel.reduction.runtime.config.AppSettings

import com.mindtravel.reduction.runtime.api.prompt.PromptLibrary

import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackagePreferences
import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.runtime.loading.settings.PluginConfigurationReceipts
import com.mindtravel.reduction.runtime.loading.settings.PluginDiagnostics

import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.PersonalTransaction
import com.mindtravel.reduction.data.storage.library.RoleNameMigration
import com.mindtravel.reduction.data.storage.library.RoleNameMigrationReceipt
import com.mindtravel.reduction.runtime.api.requiredText
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import org.json.JSONObject

/** Model profiles belong to the encrypted personal library; device bindings stay local. */
class LibrarySettings(private val store: PersonalStore,
    private val diagnosticLog: () -> com.mindtravel.reduction.logging.diagnostics.DiagnosticLog? = { com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current },
    private val configurationBoundary: (String) -> Unit = {}) : CapabilityPackagePreferences {
    init { drainConfigurationDiagnostics() }
    private val roleNames = listOf("assistant", "orchestrator", "worker")
    private val portableFields = setOf("assistantName", "wakePhrase", "voice", "autoSpeak", "promptLibrary")
    private val deviceRecord = "settings.device.v1"
    private val orchestratorChoicesRecord = "settings.device.orchestrator-choices.v1"
    private val mikaDeviceRecord = "settings.device.mika.v1"
    @Volatile var lastRoleNameMigration: RoleNameMigrationReceipt? = null
        private set

    fun bindCipher(cipher: SettingsCipher) = store.bindModelSettingsCipher(cipher)

    /** Runs the desktop database's one-time role rename and returns its receipt. Safe to call again. */
    fun migrateRoleNames(cipher: SettingsCipher): RoleNameMigrationReceipt {
        bindCipher(cipher)
        return store.transaction { RoleNameMigration.migrate(this, cipher::open, cipher::seal) }
            .also { lastRoleNameMigration = it }
    }
    fun hasDeviceSettings(): Boolean = store.transaction { meta(deviceRecord) != null }
    fun hasMikaDeviceSettings(): Boolean = store.transaction { meta(mikaDeviceRecord) != null }
    fun hasEncryptedModelSettings(): Boolean = store.transaction { meta("settings.shared-models.v1") != null }
    fun loadMikaDeviceSettings(cipher: SettingsCipher): String? = store.transaction { meta(mikaDeviceRecord)?.let(cipher::open) }
    fun saveMikaDeviceSettings(cipher: SettingsCipher, value: String?) = store.transaction { setMeta(mikaDeviceRecord, value?.let(cipher::seal)) }

    private fun values(settings: AppSettings): Map<String, String> = mapOf(
        "assistant.name" to settings.assistantName, "wake.phrase" to settings.wakePhrase,
        "voice.id" to settings.voice, "voice.autoSpeak" to settings.autoSpeak.toString(),
        "prompt.library" to settings.promptLibrary.portableText())

    private fun device(settings: AppSettings): JSONObject = settings.toJson().apply {
        portableFields.forEach(::remove)
        remove("roleModels")
    }

    private fun decode(raw: String?): AppSettings {
        if (raw == null) return AppSettings()
        val local = JSONObject(raw).apply { setOf("pcProject", "opencodeSessionId", "opencodeEnabled", "opencodeWriteEnabled").forEach(::remove) }
        val all = AppSettings().toJson()
        val required = all.keySet() - portableFields - "roleModels"
        require(local.keySet() == required || local.keySet() == required + "roleModels") { "本机设置字段与当前格式不符；原记录已保留" }
        if (local.has("roleModels")) {
            val roles = local.getJSONObject("roleModels")
            require(roles.keySet() == roleNames.toSet())
            for (name in roleNames) {
                val role = roles.getJSONObject(name)
                require(!role.has("plugin"))
                val defaults = all.getJSONObject("roleModels").getJSONObject(name)
                for (id in role.keySet().toList()) {
                    val api = role.getJSONObject(id)
                    require(!api.has("model"))
                    api.put("model", defaults.optJSONObject(id)?.optString("model").orEmpty())
                }
                role.put("plugin", defaults.getString("plugin"))
            }
        }
        local.keys().forEach { all.put(it, local.get(it)) }
        return AppSettings.fromJson(all.toString())
    }

    private fun overlay(local: AppSettings, prefs: Map<String, String>): AppSettings = local.copy(
        assistantName = prefs["assistant.name"] ?: local.assistantName,
        wakePhrase = prefs["wake.phrase"] ?: local.wakePhrase, voice = prefs["voice.id"] ?: local.voice,
        autoSpeak = prefs["voice.autoSpeak"]?.toBooleanStrict() ?: local.autoSpeak,
        promptLibrary = prefs["prompt.library"]?.let(PromptLibrary::fromPortable) ?: local.promptLibrary)

    /** One-time extraction only. These old fields never override an existing shared role. */
    private fun legacyRole(name: String, current: RoleModelProfile, prefs: Map<String, String>): RoleModelProfile {
        val prefix = "model.$name.name."
        val apis = current.apis.toMutableMap()
        for ((key, value) in prefs) if (key.startsWith(prefix)) {
            val id = key.removePrefix(prefix)
            apis[id] = (apis[id] ?: ModelApi()).copy(model = value)
        }
        return current.copy(plugin = prefs["model.$name.profile"] ?: current.plugin, apis = apis)
    }

    private fun PersonalTransaction.readSettings(cipher: SettingsCipher): AppSettings {
        val encrypted = meta(deviceRecord)
        val raw = encrypted?.let(cipher::open)
        val migrated = raw?.let { text ->
            val json = JSONObject(text)
            if (AgentDirectory.migrateLegacyRows(json)) {
                setMeta(deviceRecord, cipher.seal(json.toString()))
                json.toString()
            } else text
        }
        val local = decode(migrated)
        val prefs = preferences().portable
        val legacy = raw?.let(::JSONObject)?.has("roleModels") == true
        if (raw == null) check(meta(orchestratorChoicesRecord) == null) { "旧主管选择缺少配套设备设置；原记录已保留" }
        val roles = local.roleModels.toJson()
        for (name in roleNames) {
            var shared = modelSettings.read(name)
            if (shared == null && (legacy || prefs.keys.any { it.startsWith("model.$name.") })) {
                var candidate = legacyRole(name, RoleModelProfile.read(roles.getJSONObject(name)), prefs)
                if (name == "orchestrator") meta(orchestratorChoicesRecord)?.let { ciphertext ->
                    check(legacy) { "旧主管选择缺少配套设备设置；原记录已保留" }
                    val choice = JSONObject(cipher.open(ciphertext))
                    require(choice.keySet() == setOf("version", "plugin", "models") && choice.opt("version") == 1)
                    val models = choice.getJSONObject("models")
                    candidate = RoleModelProfile(choice.requiredText("plugin"),
                        (candidate.apis.keys + models.keySet()).associateWith { id ->
                            (candidate.apis[id] ?: ModelApi()).copy(model = if (models.has(id)) models.requiredText(id) else "")
                        })
                }
                shared = candidate.toJson()
                modelSettings.write(name, shared)
            }
            if (shared != null) roles.put(name, shared)
        }
        return overlay(local, prefs).copy(roleModels = RoleModels.read(roles))
    }

    fun load(cipher: SettingsCipher): AppSettings {
        bindCipher(cipher)
        return store.transaction {
            lastRoleNameMigration = RoleNameMigration.migrate(this, cipher::open, cipher::seal)
            readSettings(cipher)
        }
    }

    private fun PersonalTransaction.ui(settings: AppSettings): JSONObject {
        val statuses = JSONObject()
        val revisions = JSONObject()
        for (name in roleNames) {
            val status = modelSettings.status(name)
            statuses.put(name, status.toJson())
            revisions.put(name, status.revision)
        }
        return settings.toJson().put("settingsContext", JSONObject().put("libraryId", libraryId.value).put("roleRevisions", revisions))
            .put("modelSettings", JSONObject().put("scope", "personal_library").put("roles", statuses))
    }

    fun loadForUi(cipher: SettingsCipher, runtime: (AppSettings) -> AppSettings = { it }): String {
        bindCipher(cipher)
        return store.transaction {
            lastRoleNameMigration = RoleNameMigration.migrate(this, cipher::open, cipher::seal)
            ui(runtime(readSettings(cipher))).toString()
        }
    }

    private fun PersonalTransaction.checkContext(context: JSONObject, roles: Collection<String>) {
        require(context.keySet() == setOf("libraryId", "roleRevisions"))
        require(context.getJSONObject("roleRevisions").keySet() == roleNames.toSet())
        if (context.getString("libraryId") != libraryId.value) throw SettingsEdit.WrongLibrary()
        for (name in roles) {
            val status = modelSettings.status(name)
            if (status.syncState == "unavailable") throw com.mindtravel.reduction.data.storage.library.ModelSettingsException(
                status.code ?: "stored_configuration_unavailable", "共享模型设置暂时无法读取")
            if (context.getJSONObject("roleRevisions").getString(name) != status.revision) throw SettingsEdit.Conflict()
        }
    }

    /** Runs after commit observers; a library adopted during commit cannot produce a foreign-library success. */
    private fun checkCommittedScope(context: JSONObject?) {
        if (context != null && store.libraryId.value != context.getString("libraryId")) throw SettingsEdit.WrongLibrary()
    }

    @JvmOverloads
    fun save(cipher: SettingsCipher, proposed: AppSettings, original: AppSettings,
             context: JSONObject? = null, beforeCommit: (AppSettings) -> Unit = {}): String {
        bindCipher(cipher)
        // beforeCommit is a caller callback that may run before the first write.
        val snapshot = store.writeTransaction {
            lastRoleNameMigration = RoleNameMigration.migrate(this, cipher::open, cipher::seal)
            val current = readSettings(cipher)
            if (context != null) {
                val originalRoles = original.roleModels.toJson()
                val nextRoles = proposed.roleModels.toJson()
                checkContext(context, roleNames.filter {
                    !sameSettingsValue(originalRoles.getJSONObject(it), nextRoles.getJSONObject(it))
                })
            }
            beforeCommit(current)
            val next = SettingsEdit.between(original, proposed).resolve(current)
            persistSettings(cipher, next, current)
            // Configuration, role revisions and library identity are read back in this same transaction.
            ui(readSettings(cipher)).toString()
        }
        checkCommittedScope(context)
        return snapshot
    }

    fun saveEdit(cipher: SettingsCipher, raw: String): String = SettingsSaveReceipt.capture {
        val edit = SettingsEdit.read(raw)
        save(cipher, edit.proposed, edit.original, edit.context)
    }

    /** Candidate configurations are returned only for this explicit user configuration operation. */
    fun modelSettingsConflict(cipher: SettingsCipher, raw: String): String = SettingsSaveReceipt.capturePayload {
        val request = JSONObject(raw)
        val mode = request.requiredText("mode")
        val expectedFields = setOf("mode", "role", "settingsContext") +
            if (mode == "resolve") setOf("candidateId") else emptySet()
        require(mode in setOf("read", "resolve") && request.keySet() == expectedFields)
        val role = request.requiredText("role").also { require(it in roleNames) }
        val context = request.getJSONObject("settingsContext")
        bindCipher(cipher)
        val result = store.transaction {
            lastRoleNameMigration = RoleNameMigration.migrate(this, cipher::open, cipher::seal)
            checkContext(context, listOf(role))
            val current = readSettings(cipher)
            if (mode == "read") {
                val candidate = modelSettings.read(role) ?: current.roleModels.toJson().getJSONObject(role)
                JSONObject().put("role", role)
                    .put("current", JSONObject().put("id", JSONObject.NULL).put("configuration", candidate))
                    .put("candidates", org.json.JSONArray(modelSettings.conflicts(role).map {
                        JSONObject().put("id", it.id).put("configuration", it.configuration())
                    }))
                    .put("settingsContext", ui(current).getJSONObject("settingsContext"))
            } else {
                val id = if (request.isNull("candidateId")) null else request.requiredText("candidateId")
                modelSettings.resolve(role, id, context.getJSONObject("roleRevisions").getString(role))
                JSONObject().put("settings", ui(readSettings(cipher)))
            }
        }
        checkCommittedScope(context)
        result
    }

    fun importLegacy(cipher: SettingsCipher, saved: AppSettings): Boolean {
        bindCipher(cipher)
        return store.transaction {
            if (meta(deviceRecord) != null) return@transaction false
            check(meta(orchestratorChoicesRecord) == null) { "旧主管选择缺少配套设备设置；原记录已保留" }
            val prefs = preferences().portable
            val roles = saved.roleModels.toJson()
            for (name in roleNames) if (modelSettings.read(name) == null) {
                modelSettings.write(name, legacyRole(name, RoleModelProfile.read(roles.getJSONObject(name)), prefs).toJson())
            }
            val current = readSettings(cipher)
            persistSettings(cipher, overlay(saved, prefs).copy(roleModels = current.roleModels), current)
            true
        }
    }

    private fun PersonalTransaction.persistSettings(cipher: SettingsCipher, next: AppSettings, current: AppSettings) {
        val prefs = preferences()
        val beforeRoles = current.roleModels.toJson()
        val nextRoles = next.roleModels.toJson()
        for (name in roleNames) if (!sameSettingsValue(beforeRoles.getJSONObject(name), nextRoles.getJSONObject(name))) {
            val status = modelSettings.status(name)
            if (status.conflictIds.isNotEmpty()) throw SettingsEdit.UnresolvedModelConflict()
            modelSettings.write(name, nextRoles.getJSONObject(name), status.revision)
        }
        // Preserve the complete old ciphertext before retiring its active model fields.
        meta(deviceRecord)?.let { old ->
            if (JSONObject(cipher.open(old)).has("roleModels") && meta("settings.migration.device-models.v1") == null)
                setMeta("settings.migration.device-models.v1", old)
        }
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

    fun drainConfigurationDiagnostics(log: com.mindtravel.reduction.logging.diagnostics.DiagnosticLog? = diagnosticLog()): Int {
        if(log==null)return 0
        return try {
            val pending=store.transaction { JSONObject(meta("plugin.configuration.outbox.v1") ?: "{}") };var sent=0
            for(operation in pending.keys()) {
                val events=pending.getJSONArray(operation)
                if((0 until events.length()).any { log.publish(events.getJSONObject(it))==null })break
                configurationBoundary("published")
                store.transaction {
                    val current=JSONObject(meta("plugin.configuration.outbox.v1") ?: "{}")
                    if (sameSettingsValue(current.optJSONArray(operation), events)) {
                        current.remove(operation)
                        setMeta("plugin.configuration.outbox.v1", current.toString())
                    }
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
    // Android's platform JSON classes lack the desktop library's similar() methods.
    private fun sameSettingsValue(left: Any?, right: Any?) =
        PluginConfigurationReceipts.canonical(left) == PluginConfigurationReceipts.canonical(right)

    private fun configurationHash(value: JSONObject)=PluginConfigurationReceipts.digest(PluginConfigurationReceipts.canonical(value).toByteArray(Charsets.UTF_8))

}
