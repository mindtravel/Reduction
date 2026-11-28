package com.mindtravel.reduction.ui.bridge

import com.mindtravel.reduction.core.Logs
import com.mindtravel.reduction.core.journal.PersonalLog
import com.mindtravel.reduction.feature.chat.ui.Conversation
import com.mindtravel.reduction.feature.settings.data.SettingsRepository

class SettingsBridge(
    private val settings: SettingsRepository,
    private val conversation: Conversation,
    private val journal: PersonalLog? = null,
    private val appearance: com.mindtravel.reduction.core.settings.LibraryAppearance,
    private val pairedModels: () -> org.json.JSONObject? = { null }
) {
    fun loadAppearance() = appearance.export().toString()
    fun setAppearance(key: String, value: String): Boolean = runCatching { appearance.set(key, value) }.getOrElse {
        Logs.add("Appearance save failed: ${it.javaClass.simpleName}")
        false
    }

    fun loadSettings(): String {
        val raw = settings.loadForUi()
        if (raw.isEmpty()) return raw
        val paired = try { pairedModels() } catch (_: Exception) { null } ?: return raw
        return org.json.JSONObject(raw).put("pairedApi",paired).toString()
    }

    fun saveSettings(json: String): Boolean = runCatching {
        settings.saveEdit(json)
        // The values are not logged: they include the API key.
        journal?.action("settings.save")
        true
    }.getOrElse {
        Logs.add("saveSettings failed: ${it.message}")
        false
    }

    fun loadHistory(): String = conversation.historyJson()
    fun chatPageState(raw: String): Boolean = conversation.chatPageState(raw)
    fun acknowledgeChatRender(raw: String): Boolean = conversation.acknowledgeChatRender(raw)
    fun recordChatDraft(raw: String): Boolean = conversation.recordChatDraft(raw)

    fun clearHistory() = conversation.clear()
}
