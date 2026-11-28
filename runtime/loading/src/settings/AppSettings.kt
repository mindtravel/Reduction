package com.mindtravel.reduction.core.settings


import org.json.JSONArray
import org.json.JSONObject

data class AgentDirectory(val path: String, val writable: Boolean, val hasWriteFlag: Boolean = true, val projectId: String = "") {
    fun toJson(): JSONObject = JSONObject().put("path", path).apply {
        if (hasWriteFlag) put("writable", writable)
        if (projectId.isNotEmpty()) put("projectId", projectId)
    }
}

data class AppSettings(
    val apiKey: String = ReleaseSettings.defaults.apiKey,
    val voice: String = ReleaseSettings.defaults.voice,
    val autoSpeak: Boolean = ReleaseSettings.defaults.autoSpeak,
    val pcHost: String = ReleaseSettings.defaults.pcHost,
    val pcPort: Int = ReleaseSettings.defaults.pcPort,
    val pcUser: String = ReleaseSettings.defaults.pcUser,
    val webSearchEnabled: Boolean = ReleaseSettings.defaults.webSearchEnabled,
    val calculatorEnabled: Boolean = ReleaseSettings.defaults.calculatorEnabled,
    val wakeWordEnabled: Boolean = ReleaseSettings.defaults.wakeWordEnabled,
    val bargeInEnabled: Boolean = ReleaseSettings.defaults.bargeInEnabled,
    val headsetMicEnabled: Boolean = ReleaseSettings.defaults.headsetMicEnabled,
    val opencodeEnabled: Boolean = ReleaseSettings.defaults.opencodeEnabled,
    val opencodeWriteEnabled: Boolean = ReleaseSettings.defaults.opencodeWriteEnabled,
    val opencodeSessionId: String = ReleaseSettings.defaults.opencodeSessionId,
    val pcProject: String = ReleaseSettings.defaults.pcProject,
    val agentDirectories: List<AgentDirectory> = ReleaseSettings.defaults.agentDirectories.toList(),
    val assistantName: String = ReleaseSettings.defaults.assistantName,
    val wakePhrase: String = ReleaseSettings.defaults.wakePhrase,
    val promptLibrary: PromptLibrary = ReleaseSettings.defaults.promptLibrary,
    val roleModels: RoleModels = ReleaseSettings.defaults.roleModels
) {
    val assistantProfile get() = roleModels.assistant.plugin
    val assistantApi get() = roleModels.assistant.api()
    val assistantModel get() = roleModels.assistant.model()
    val missingAssistantApi get() = roleModels.assistant.missingApi()
    val chiefProfile get() = roleModels.chief.plugin
    val chiefApi get() = roleModels.chief.api()
    val chiefModel get() = roleModels.chief.model()
    val missingChiefApi get() = roleModels.chief.missingApi()
    val staffProfile get() = roleModels.staff.plugin
    val staffApi get() = roleModels.staff.api()
    val staffModel get() = roleModels.staff.model()
    val missingStaffApi get() = roleModels.staff.missingApi()
    val effectiveWakePhrase: String get() = wakePhrase.ifBlank {
        if (assistantName.matches(Regex("[A-Za-z]+(?: [A-Za-z]+)*"))) "Hi $assistantName" else "Hi Reduction"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("apiKey", apiKey)
        put("roleModels", roleModels.toJson())
        put("promptLibrary", promptLibrary.toJson())
        put("assistantName", assistantName)
        put("wakePhrase", wakePhrase)
        put("voice", voice)
        put("autoSpeak", autoSpeak)
        put("pcHost", pcHost)
        put("pcPort", pcPort)
        put("pcUser", pcUser)
        put("webSearchEnabled", webSearchEnabled)
        put("calculatorEnabled", calculatorEnabled)
        put("wakeWordEnabled", wakeWordEnabled)
        put("bargeInEnabled", bargeInEnabled)
        put("headsetMicEnabled", headsetMicEnabled)
        put("opencodeEnabled", opencodeEnabled)
        put("opencodeWriteEnabled", opencodeWriteEnabled)
        put("opencodeSessionId", opencodeSessionId)
        put("pcProject", pcProject)
        put("agentDirectories", JSONArray(agentDirectories.map { it.toJson() }))
    }

    companion object {
        val SUPPORTED_VOICES = setOf("stella", "tide", "android-system")
        /** On the computer; "~" is the home directory of the user the phone logs in as. */
        val DEFAULT_PROJECT: String get() = ReleaseSettings.defaults.pcProject

        fun fromJson(raw: String): AppSettings {
            val json = JSONObject(raw)
            val keys = setOf("apiKey", "voice", "pcHost", "pcUser", "opencodeSessionId", "pcProject", "assistantName", "wakePhrase", "autoSpeak", "webSearchEnabled", "calculatorEnabled", "wakeWordEnabled", "bargeInEnabled", "headsetMicEnabled", "opencodeEnabled", "opencodeWriteEnabled", "pcPort", "promptLibrary", "agentDirectories", "roleModels")
            require(json.keys().asSequence().toSet() == keys) { "设置字段与协议不符" }
            val port = json.get("pcPort")
            require(port is Int && port in 1..65535) { "pcPort 需要 1 到 65535 的整数" }
            val grants = json.getJSONArray("agentDirectories")
            val dirs = (0 until grants.length()).map { index ->
                val entry = grants.getJSONObject(index)
                require(entry.keys().asSequence().all { it in setOf("path", "writable", "projectId") })
                val path = entry.requiredText("path")
                require(path.isNotBlank()) { "目录不能为空" }
                AgentDirectory(path, entry.requiredFlag("writable"), projectId =
                    if (entry.has("projectId")) entry.requiredText("projectId") else "")
            }
            return AppSettings(
                apiKey = json.requiredText("apiKey"),
                voice = json.requiredText("voice"),
                pcHost = json.requiredText("pcHost"),
                pcUser = json.requiredText("pcUser"),
                opencodeSessionId = json.requiredText("opencodeSessionId"),
                pcProject = json.requiredText("pcProject"),
                assistantName = json.requiredText("assistantName"),
                wakePhrase = json.requiredText("wakePhrase"),
                autoSpeak = json.requiredFlag("autoSpeak"),
                webSearchEnabled = json.requiredFlag("webSearchEnabled"),
                calculatorEnabled = json.requiredFlag("calculatorEnabled"),
                wakeWordEnabled = json.requiredFlag("wakeWordEnabled"),
                bargeInEnabled = json.requiredFlag("bargeInEnabled"),
                headsetMicEnabled = json.requiredFlag("headsetMicEnabled"),
                opencodeEnabled = json.requiredFlag("opencodeEnabled"),
                opencodeWriteEnabled = json.requiredFlag("opencodeWriteEnabled"),
                pcPort = port, agentDirectories = dirs,
                roleModels = RoleModels.read(json.getJSONObject("roleModels")),
                promptLibrary = PromptLibrary.fromJson(json.getJSONObject("promptLibrary"))
            ).also {
                require(it.voice in SUPPORTED_VOICES) { "未知音色" }
            }
        }
    }
}

internal fun JSONObject.requiredText(key: String): String =
    get(key) as? String ?: throw IllegalArgumentException("字段 " + key + " 需要字符串")
internal fun JSONObject.requiredFlag(key: String): Boolean =
    get(key) as? Boolean ?: throw IllegalArgumentException("字段 " + key + " 需要布尔值")
