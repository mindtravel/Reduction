// Generated from card-write-contract.json by dev/build/generate-card-write-contract.mjs.
package com.mindtravel.reduction.plugin.standard.cards

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader
import com.google.gson.JsonPrimitive

internal object CardWriteContract {
    private data class FieldRule(val type: String, val required: Boolean, val nullable: Boolean, val requiredKinds: Set<String>)
    private data class ResultRule(val kind: String, val actions: Set<String>?, val retainDraft: Boolean)
    private val actions = setOf("create", "save", "move", "delete", "restore", "rename")
    private const val discriminator = "status"
    private const val invalid = "unconfirmed"
    private const val additionalProperties = true
    private val fields = mapOf(
        "status" to FieldRule("string", true, false, emptySet()),
        "cardId" to FieldRule("string", false, false, setOf("success")),
        "path" to FieldRule("string", false, false, emptySet()),
        "revision" to FieldRule("string", false, false, emptySet()),
        "attachmentIds" to FieldRule("array", false, false, emptySet()),
        "trashId" to FieldRule("string", false, false, emptySet())
    )
    private val results = mapOf(
        "created" to ResultRule("success", setOf("create"), false),
        "saved" to ResultRule("success", setOf("save"), false),
        "renamed" to ResultRule("success", setOf("rename"), false),
        "moved" to ResultRule("success", setOf("move"), false),
        "deleted" to ResultRule("success", setOf("delete"), false),
        "restored" to ResultRule("success", setOf("restore"), false),
        "version_conflict" to ResultRule("rejected", null, false),
        "path_conflict" to ResultRule("rejected", null, false),
        "scope_changed" to ResultRule("scope", null, false),
        "operation_conflict" to ResultRule("rejected", null, false),
        "not_found" to ResultRule("rejected", null, false),
        "invalid" to ResultRule("rejected", null, false),
        "limit" to ResultRule("rejected", null, false),
        "forbidden" to ResultRule("rejected", null, false)
    )

    fun validate(value: Any?, action: String? = null): Boolean {
        val row = value as? JSONObject ?: return false
        if (action != null && action !in actions) return false
        for ((name, field) in fields) {
            if (!row.has(name)) { if (field.required) return false; continue }
            val data = row.opt(name)
            if (data === JSONObject.NULL && field.nullable) continue
            if (field.type == "string") {
                if (data !is String) return false
            } else if (data !is JSONArray || (0 until data.length()).any { data.opt(it) !is String }) return false
        }
        if (!additionalProperties && row.keys().asSequence().any { it !in fields }) return false
        val policy = results[row.opt(discriminator) as? String] ?: return false
        if (action != null && policy.actions != null && action !in policy.actions) return false
        return fields.none { (name, rule) -> policy.kind in rule.requiredKinds && !row.has(name) }
    }

    fun classify(value: Any?, action: String? = null): String =
        if (validate(value, action)) results[(value as JSONObject).getString(discriminator)]!!.kind else invalid

    fun requireReceipt(value: JSONObject, action: String? = null): JSONObject = value.also {
        require(validate(it, action)) { "Invalid card-write receipt" }
    }

    // JsonReader supplies structural parsing. Exclude legacy lenient tokens
    // (uppercase literals and raw controls) that JSON.parse rejects.
    private val jsonToken = Regex("""[ \t\r\n]+|[{}\[\],:]|"(?:[^"\\\u0000-\u001F]|\\(?:["\\/bfnrt]|u[0-9A-Fa-f]{4}))*"|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?|true|false|null""")
    private fun jsonTokens(raw: String): Boolean {
        var offset = 0
        while (offset < raw.length) {
            val token = jsonToken.find(raw, offset) ?: return false
            if (token.range.first != offset) return false
            offset = token.range.last + 1
        }
        return true
    }

    private fun readValue(reader: JsonReader): Any = when (reader.peek()) {
        JsonToken.BEGIN_OBJECT -> JSONObject().apply {
            reader.beginObject()
            while (reader.hasNext()) put(reader.nextName(), readValue(reader))
            reader.endObject()
        }
        JsonToken.BEGIN_ARRAY -> JSONArray().apply {
            reader.beginArray()
            while (reader.hasNext()) put(readValue(reader))
            reader.endArray()
        }
        JsonToken.STRING -> reader.nextString()
        JsonToken.NUMBER -> JsonPrimitive(reader.nextString()).asNumber
        JsonToken.BOOLEAN -> reader.nextBoolean()
        JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
        else -> throw IllegalArgumentException("Invalid JSON value")
    }

    fun parse(raw: String, action: String? = null): JSONObject? = try {
        if (!jsonTokens(raw)) null else JsonReader(StringReader(raw)).use { reader ->
            reader.isLenient = false
            val value = readValue(reader)
            if (reader.peek() != JsonToken.END_DOCUMENT || !validate(value, action)) null else value as JSONObject
        }
    } catch (_: Exception) { null }
}
