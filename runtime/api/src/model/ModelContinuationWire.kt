package com.mindtravel.reduction.runtime.api.model

import org.json.JSONObject

/** Transport envelope only. Its payload is interpreted exclusively by the owning model adapter. */
fun writeModelContinuation(value: ModelContinuation): JSONObject = JSONObject()
    .put("provider", value.binding.provider).put("model", value.binding.model)
    .put("configuration", value.binding.configuration).put("payload", value.payload)

fun readModelContinuation(value: JSONObject): ModelContinuation {
    require(value.keySet() == setOf("provider", "model", "configuration", "payload")) { "模型续接信息字段无效" }
    return ModelContinuation(ModelBinding(value.getString("provider"), value.getString("model"), value.getString("configuration")), value.getString("payload"))
}
