package com.mindtravel.reduction.plugin.standard.settings

import com.mindtravel.reduction.data.storage.library.ModelSettingsException
import org.json.JSONException
import org.json.JSONObject

/** Shared Android/desktop wire. Exception messages and input values never enter a failure receipt. */
object SettingsSaveReceipt {
    fun capture(loadActualSettings: () -> String): String =
        capturePayload { JSONObject().put("settings", JSONObject(loadActualSettings())) }

    fun capturePayload(payload: () -> JSONObject): String = try {
        payload().put("version", 1).put("ok", true).toString()
    } catch (failure: Exception) {
        val code = when (failure) {
            is SettingsEdit.WrongLibrary -> "library_changed"
            is SettingsEdit.UnresolvedModelConflict -> "model_conflict"
            is SettingsEdit.Conflict -> "revision_conflict"
            is ModelSettingsException -> failure.code
            is IllegalArgumentException, is JSONException -> "invalid_settings"
            else -> "unavailable"
        }
        val message = when (code) {
            "library_changed" -> "个人资料库已切换，请保留草稿并重新打开设置。"
            "revision_conflict" -> "模型设置已在其他设备或窗口修改，请保留草稿并重新读取。"
            "model_conflict" -> "模型设置存在同步冲突，请保留草稿并先核对完整配置。"
            "invalid_settings" -> "设置格式无效，草稿已保留。"
            else -> "尚未确认保存结果，请保留草稿并重新读取设置。"
        }
        JSONObject().put("version", 1).put("ok", false).put("code", code).put("message", message).toString()
    }
}
