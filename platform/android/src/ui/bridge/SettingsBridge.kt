package com.mindtravel.reduction.platform.android.ui.bridge

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.platform.android.settings.data.SettingsRepository

class SettingsBridge(
    private val settings: SettingsRepository,
    private val conversation: Conversation,
    private val journal: PersonalLog? = null,
    private val appearance: com.mindtravel.reduction.plugin.standard.settings.LibraryAppearance,
    private val pairedModels: () -> org.json.JSONObject? = { null }
) {
    fun loadAppearance() = appearance.export().toString()
    fun setAppearance(key: String, value: String): Boolean = runCatching { appearance.set(key, value) }.getOrElse {
        Logs.add("Appearance save failed: ${it.javaClass.simpleName}")
        false
    }

    fun loadSettings(): String = settings.loadForUi()

    fun resolveModelProfile(role: String, draft: String): String {
        val paired = try { pairedModels() } catch (_: Exception) { null }
        val preview = com.mindtravel.reduction.runtime.model.ModelSelectionPreview.preview(role,draft,paired)
        val taskRole = paired?.let { com.mindtravel.reduction.runtime.model.TaskModelRoles.parse(it.optJSONObject("taskRoles")) }
            ?.optJSONObject(role) ?: return preview
        return org.json.JSONObject(preview).put("taskRole",taskRole).toString()
    }

    fun saveSettings(json: String): String {
        val result = try { settings.saveEdit(json) } catch (failure: Exception) {
            com.mindtravel.reduction.plugin.standard.settings.SettingsSaveReceipt.capture { throw failure }
        }
        val receipt = org.json.JSONObject(result)
        if (receipt.opt("ok") == true) journal?.action("settings.save")
        else Logs.add("saveSettings failed: " + receipt.optString("code", "unavailable"))
        return result
    }

    fun modelSettingsConflict(raw: String): String {
        val result = try { settings.modelSettingsConflict(raw) } catch (failure: Exception) {
            com.mindtravel.reduction.plugin.standard.settings.SettingsSaveReceipt.capture { throw failure }
        }
        if (org.json.JSONObject(result).opt("ok") == true && org.json.JSONObject(raw).optString("mode") == "resolve")
            journal?.action("settings.model_conflict.resolve")
        return result
    }

    fun loadHistory(): String = conversation.historyJson()
    fun chatPageState(raw: String): Boolean = conversation.chatPageState(raw)
    fun acknowledgeChatRender(raw: String): Boolean = conversation.acknowledgeChatRender(raw)
    fun recordChatDraft(raw: String): Boolean = conversation.recordChatDraft(raw)

    fun clearHistory() = conversation.clear()
}
