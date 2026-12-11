package com.mindtravel.reduction.runtime.config

import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.api.requiredFlag
import com.mindtravel.reduction.runtime.api.requiredText
import com.mindtravel.reduction.runtime.api.prompt.PromptLibrary
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import org.json.JSONArray
import org.json.JSONObject

data class AppSettings(
    val apiKey: String = ReleaseSettings.defaults.apiKey,
    val voice: String = ReleaseSettings.defaults.voice,
    val autoSpeak: Boolean = ReleaseSettings.defaults.autoSpeak,
    override val pcHost: String = ReleaseSettings.defaults.pcHost,
    override val pcPort: Int = ReleaseSettings.defaults.pcPort,
    override val pcUser: String = ReleaseSettings.defaults.pcUser,
    override val webSearchEnabled: Boolean = ReleaseSettings.defaults.webSearchEnabled,
    override val calculatorEnabled: Boolean = ReleaseSettings.defaults.calculatorEnabled,
    val wakeWordEnabled: Boolean = ReleaseSettings.defaults.wakeWordEnabled,
    val bargeInEnabled: Boolean = ReleaseSettings.defaults.bargeInEnabled,
    val headsetMicEnabled: Boolean = ReleaseSettings.defaults.headsetMicEnabled,
    override val agentDirectories: List<AgentDirectory> = ReleaseSettings.defaults.agentDirectories.toList(),
    val assistantName: String = ReleaseSettings.defaults.assistantName,
    val wakePhrase: String = ReleaseSettings.defaults.wakePhrase,
    val promptLibrary: PromptLibrary = ReleaseSettings.defaults.promptLibrary,
    override val roleModels: RoleModels = ReleaseSettings.defaults.roleModels
) : com.mindtravel.reduction.runtime.permissions.WorkspaceOfficeSettings {
    val assistantProfile get() = roleModels.assistant.plugin
    val assistantApi get() = roleModels.assistant.api()
    val assistantModel get() = roleModels.assistant.model()
    val missingAssistantApi get() = roleModels.assistant.missingApi()
    val orchestratorProfile get() = roleModels.orchestrator.plugin
    val orchestratorApi get() = roleModels.orchestrator.api()
    val orchestratorModel get() = roleModels.orchestrator.model()
    val missingOrchestratorApi get() = roleModels.orchestrator.missingApi()
    val workerProfile get() = roleModels.worker.plugin
    val workerApi get() = roleModels.worker.api()
    val workerModel get() = roleModels.worker.model()
    val missingWorkerApi get() = roleModels.worker.missingApi()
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
        put("agentDirectories", JSONArray(agentDirectories.map { it.toJson() }))
    }

    companion object {
        val SUPPORTED_VOICES = DeepSeekVoices.ALL + "android-system"
        fun fromJson(raw: String): AppSettings {
            val json = JSONObject(raw)
            val keys = setOf("apiKey", "voice", "pcHost", "pcUser", "assistantName", "wakePhrase", "autoSpeak", "webSearchEnabled", "calculatorEnabled", "wakeWordEnabled", "bargeInEnabled", "headsetMicEnabled", "pcPort", "promptLibrary", "agentDirectories", "roleModels")
            // Retired fields are dropped on read: a previous default project, and the removed OpenCode tool switches.
            val retired = setOf("pcProject", "opencodeSessionId", "opencodeEnabled", "opencodeWriteEnabled")
            require(json.keys().asSequence().toSet() - retired == keys) { "设置字段与协议不符" }
            val port = json.get("pcPort")
            require(port is Int && port in 1..65535) { "pcPort 需要 1 到 65535 的整数" }
            val grants = json.getJSONArray("agentDirectories")
            val dirs = (0 until grants.length()).map { index ->
                val entry = grants.getJSONObject(index)
                require(entry.keys().asSequence().all { it in setOf("path", "writable", "projectId", "cardFolders") })
                val path = entry.requiredText("path")
                require(path.isNotBlank()) { "目录不能为空" }
                val cardFolders = if (entry.has("cardFolders")) {
                    val array = entry.getJSONArray("cardFolders")
                    (0 until array.length()).map { array.getString(it).trim() }.also { names ->
                        require(names.all(String::isNotBlank) && names.distinct().size == names.size) {
                            "卡片文件夹不能为空或重复"
                        }
                    }
                } else emptyList()
                AgentDirectory(path, entry.requiredFlag("writable"), projectId =
                    if (entry.has("projectId")) entry.requiredText("projectId") else "",
                    cardFolders = cardFolders)
            }
            return AppSettings(
                apiKey = json.requiredText("apiKey"),
                voice = json.requiredText("voice"),
                pcHost = json.requiredText("pcHost"),
                pcUser = json.requiredText("pcUser"),
                assistantName = json.requiredText("assistantName"),
                wakePhrase = json.requiredText("wakePhrase"),
                autoSpeak = json.requiredFlag("autoSpeak"),
                webSearchEnabled = json.requiredFlag("webSearchEnabled"),
                calculatorEnabled = json.requiredFlag("calculatorEnabled"),
                wakeWordEnabled = json.requiredFlag("wakeWordEnabled"),
                bargeInEnabled = json.requiredFlag("bargeInEnabled"),
                headsetMicEnabled = json.requiredFlag("headsetMicEnabled"),
                pcPort = port, agentDirectories = dirs,
                roleModels = RoleModels.read(json.getJSONObject("roleModels")),
                promptLibrary = PromptLibrary.fromJson(json.getJSONObject("promptLibrary"))
            ).also {
                require(it.voice in SUPPORTED_VOICES) { "未知音色" }
            }
        }
    }
}
