package com.mindtravel.reduction.runtime.api.card

import com.mindtravel.reduction.runtime.api.CanonicalJson
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Some model gateways quote the nested object again. Decode that transport layer once. */
fun cardOperation(args: JSONObject): JSONObject? {
    val misplaced = args.keys().asSequence().filterNot { it in setOf("card","do","summary") }.toList()
    require(misplaced.isEmpty()) { "字段 ${misplaced.joinToString()} 属于 do。示例：{\"card\":\"卡名\",\"do\":{\"note\":\"单行原文\"}}" }
    if (!args.has("do")) return null
    val value = args.get("do")
    if (value is JSONObject) return value
    if (value is String) {
        val parser = JSONTokener(value)
        val parsed = runCatching { parser.nextValue() }.getOrNull()
        if (parsed is JSONObject && parser.nextClean().code == 0) return parsed
    }
    throw IllegalArgumentException("""do 需要一个 CARD 组件对象，例如 {"media":"附件编号","caption":"图注"}""")
}

fun tableOperationId(id: String, op: JSONObject): String = CanonicalJson.digest(
    CanonicalJson.canonical(JSONArray().put("table-edit-v1").put(id).put(op)).toByteArray(Charsets.UTF_8))
