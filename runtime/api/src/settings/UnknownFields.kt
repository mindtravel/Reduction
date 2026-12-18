package com.mindtravel.reduction.runtime.api.settings

import org.json.JSONArray
import org.json.JSONObject

/**
 * Fields a newer release wrote that this one does not know. Reading keeps them verbatim and
 * writing puts them back, so adding a model setting never makes older copies refuse the whole
 * configuration or drop the field when they save. Values may be credentials: never rendered.
 */
class UnknownFields private constructor(private val fields: JSONObject) {
    val isEmpty: Boolean get() = fields.length() == 0

    /** Adds the kept fields to [target]; a field this release writes itself always wins. */
    fun writeTo(target: JSONObject): JSONObject = target.apply {
        for (name in fields.keys().asSequence().toList()) if (!has(name)) put(name, copy(fields.get(name)))
    }

    // Compared by content, independent of key order, so an unchanged entry is not a fictitious edit.
    override fun equals(other: Any?) = other is UnknownFields && canonical(fields) == canonical(other.fields)
    override fun hashCode() = canonical(fields).hashCode()
    override fun toString() = "UnknownFields(${fields.keys().asSequence().sorted().toList()})"

    companion object {
        val NONE = UnknownFields(JSONObject())

        // Names that alter a page object when decoded there are refused rather than kept.
        private val reserved = setOf("__proto__", "constructor", "prototype")

        fun of(json: JSONObject, known: (String) -> Boolean): UnknownFields {
            val kept = JSONObject()
            for (name in json.keys().asSequence().toList()) if (!known(name)) {
                require(name !in reserved) { "模型配置字段名无效：$name" }
                kept.put(name, copy(json.get(name)))
            }
            return if (kept.length() == 0) NONE else UnknownFields(kept)
        }

        private fun copy(value: Any?): Any? = when (value) {
            is JSONObject -> JSONObject(value.toString())
            is JSONArray -> JSONArray(value.toString())
            else -> value
        }

        private fun canonical(value: Any?): String = when (value) {
            is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") {
                JSONObject.quote(it) + ":" + canonical(value.get(it))
            }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
            is String -> JSONObject.quote(value)
            else -> value.toString()
        }
    }
}
