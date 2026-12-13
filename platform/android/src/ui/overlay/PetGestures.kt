package com.mindtravel.reduction.platform.android.ui.overlay

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal enum class PetGesture { TAP, DOUBLE_TAP, LONG_PRESS, EDGE_PULL }

internal enum class PetGestureAction { TOGGLE_INPUT, OPEN_CARD, HOLD_TALK, SHOW_TOOLS }

internal class PetGestures(context: Context) {
    private enum class LongPress(val id: String, val label: String, val action: PetGestureAction) {
        TALK("hold-talk", "按住说话", PetGestureAction.HOLD_TALK),
        TOOLS("show-tools", "显示录音和截屏", PetGestureAction.SHOW_TOOLS),
        CARD("open-card", "打开卡片", PetGestureAction.OPEN_CARD);
    }

    private val preferences = context.getSharedPreferences("pet_gestures", Context.MODE_PRIVATE)
    @Volatile private var selected = preferences.getString("long_press", null).let { saved ->
        LongPress.entries.firstOrNull { it.id == saved } ?: LongPress.TALK
    }

    fun longPressSettings(): String {
        val options = LongPress.entries.map { JSONObject().put("id", it.id).put("label", it.label) }
        return JSONObject().put("selected", selected.id).put("options", JSONArray(options)).toString()
    }

    @Synchronized
    fun setLongPress(action: String): Boolean {
        val choice = LongPress.entries.firstOrNull { it.id == action } ?: return false
        if (!preferences.edit().putString("long_press", choice.id).commit()) return false
        selected = choice
        return true
    }

    fun action(gesture: PetGesture): PetGestureAction = when (gesture) {
        PetGesture.TAP -> PetGestureAction.TOGGLE_INPUT
        PetGesture.DOUBLE_TAP -> PetGestureAction.OPEN_CARD
        PetGesture.EDGE_PULL -> PetGestureAction.SHOW_TOOLS
        PetGesture.LONG_PRESS -> selected.action
    }
}
