package com.mindtravel.reduction.runtime.api

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

/** Deterministic serialization and SHA-256 used by existing persisted operation identifiers. */
object CanonicalJson {
    fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

    /** Stable across android.org.json and JSON-java, including slash/Unicode escaping. */
    fun typedDigest(value: Any?): String {
        val bytes = ByteArrayOutputStream()
        fun DataOutputStream.writeValue(item: Any?) {
            when (item) {
                null, JSONObject.NULL -> writeByte(0)
                is Boolean -> { writeByte(1); writeBoolean(item) }
                is Int, is Long -> { writeByte(2); writeLong((item as Number).toLong()) }
                is String -> {
                    writeByte(3)
                    val utf = item.toByteArray(Charsets.UTF_8)
                    writeInt(utf.size)
                    write(utf)
                }
                is JSONArray -> {
                    writeByte(4); writeInt(item.length())
                    for (i in 0 until item.length()) writeValue(item.get(i))
                }
                else -> throw IllegalArgumentException("Unexpected personal record value")
            }
        }
        DataOutputStream(bytes).use { it.writeValue(value) }
        return digest(bytes.toByteArray())
    }
}
