package com.mindtravel.reduction.runtime.api.workflow

import org.json.JSONObject

class TaskHarnessSettings(
    private val defaultProvider: String,
    private val read: () -> String?,
    private val write: (String) -> Unit,
) {
    fun load(): String {
        val value = read()?.let(::JSONObject) ?: return defaultProvider
        require(value.keys().asSequence().toSet() == setOf("kind")) { "任务 Harness 设置格式无效" }
        return value.getString("kind").also { require(it.isNotBlank()) }
    }

    fun save(kind: String) {
        require(kind.isNotBlank())
        write(JSONObject().put("kind", kind).toString())
    }
}
