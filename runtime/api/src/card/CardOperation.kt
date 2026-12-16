package com.mindtravel.reduction.runtime.api.card

import com.mindtravel.reduction.runtime.api.CanonicalJson
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal const val CARD_READ_FORMS = "只读卡片用 {\"card\":\"卡名\"}；读源码和版本用 {\"card\":\"卡名\",\"do\":{\"source\":true}}。"

/** Model-facing wording whenever a card write lost its race with a newer card version. */
const val CARD_VERSION_CHANGED = "卡片在你读过之后被改了，重新读取后再改；不要用旧内容覆盖。"

/** Model-facing wording when a body write omitted the version observed when reading the card. */
const val CARD_VERSION_REQUIRED = "修改卡片正文前先读取当前卡片或组件目录，并把同次返回的 revision 一起传入。卡片在你读过之后被改了会拒绝，重新读取后再改，不要用旧内容覆盖。"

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
