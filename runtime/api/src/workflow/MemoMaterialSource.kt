package com.mindtravel.reduction.runtime.api.workflow

import org.json.JSONObject

/** Memo lookup for selecting and freezing workspace materials. */
interface MemoMaterialSource {
    data class Option(val key: String, val title: String)

    fun materialOptions(): List<Option>
    fun snapshot(uid: String): JSONObject?
}
