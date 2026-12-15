package com.mindtravel.reduction.runtime.api.card

import com.mindtravel.reduction.runtime.api.CanonicalJson
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal const val CARD_READ_FORMS = "只读卡片用 {\"card\":\"卡名\"}；读源码和版本用 {\"card\":\"卡名\",\"do\":{\"source\":true}}。"

/** Some model gateways quote the nested object again. Decode that transport layer once. */
fun cardOperation(args: JSONObject): JSONObject? {
    val misplaced = args.keys().asSequence().filterNot { it in setOf("card","do","summary") }.sorted().toList()
    require(misplaced.isEmpty()) { "字段 ${misplaced.joinToString()} 属于 do。$CARD_READ_FORMS" }
    if (!args.has("do")) return null
    val value = args.get("do")
    if (value is JSONObject) return value
    if (value is String) {
        val parser = JSONTokener(value)
        val parsed = runCatching { parser.nextValue() }.getOrNull()
        if (parsed is JSONObject && parser.nextClean().code == 0) return parsed
    }
    throw IllegalArgumentException("do 需要一个 JSON 对象，字段放在 do 内。$CARD_READ_FORMS")
}

fun tableOperationId(id: String, op: JSONObject): String = CanonicalJson.digest(
    CanonicalJson.canonical(JSONArray().put("table-edit-v1").put(id).put(op)).toByteArray(Charsets.UTF_8))
