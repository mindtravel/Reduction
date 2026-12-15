package com.mindtravel.reduction.logging.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/** Redacts credentials before a byte enters the diagnostic store. Business text has no length limit. */
internal class DiagnosticRedactor {
    private val secrets = CopyOnWriteArraySet<String>()
    @Volatile private var orderedSecrets: List<String> = emptyList()
    // Same business text recurs on every request; keep its redacted form while the secret set is unchanged.
    private val textCache = object : LinkedHashMap<String, String>(1024, 0.75f, true) {}
    private var cachedChars = 0
    private val maxCacheChars = 8 * 1024 * 1024
    fun register(value: String) {
        if (value.isNotBlank() && secrets.add(value)) {
            synchronized(textCache) {
                orderedSecrets = secrets.sortedByDescending(String::length)
                textCache.clear()
                cachedChars = 0
            }
        }
    }
    internal fun registeredSecrets(): List<String> = orderedSecrets

    fun text(value: String): String = synchronized(textCache) {
        textCache[value]?.let { return it }
        var result = value
        for (secret in orderedSecrets) result = result.replace(secret, "[redacted]")
        result = pem.replace(result, "[redacted private key]")
        result = header.replace(result, "[redacted header]")
        result = assignment.replace(result) { it.groupValues[1] + "[redacted]" }
        result = bearer.replace(result, "Bearer [redacted]")
        result = key.replace(result, "[redacted key]")
        val cost = value.length + result.length
        if (cost <= maxCacheChars) {
            textCache[value] = result
            cachedChars += cost
            while (cachedChars > maxCacheChars && textCache.isNotEmpty()) {
                val eldest = textCache.entries.iterator()
                val first = eldest.next()
                cachedChars -= first.key.length + first.value.length
                eldest.remove()
            }
        }
        result
    }

    fun safe(value: Any?): Any = safeValue(value, false)

    private fun safeValue(value: Any?, schemaProperties: Boolean): Any = when (value) {
        null, JSONObject.NULL -> JSONObject.NULL
        is JSONObject -> JSONObject().also { out -> value.keys().forEach { name ->
            val child = value.get(name)
            val cleaned = if (credential.containsMatchIn(name)) {
                // A schema parameter called apiKey is a declaration, not an actual credential.
                if (schemaProperties && child is JSONObject) JSONObject().also { schema -> child.keys().forEach { field ->
                    schema.put(field, if (field in setOf("default", "const", "examples", "enum")) "[redacted]" else safe(child.get(field)))
                } } else "[redacted]"
            } else safeValue(child, name == "properties")
            out.put(text(name), cleaned)
        } }
        is JSONArray -> JSONArray().also { out -> for (i in 0 until value.length()) out.put(safe(value.get(i))) }
        is String -> {
            val start = value.trimStart()
            val nested = when {
                start.startsWith("{") -> runCatching { JSONObject(value) }.getOrNull()
                start.startsWith("[") -> runCatching { JSONArray(value) }.getOrNull()
                else -> null
            }
            val cleaned = nested?.let { safe(it).toString() }
            if (cleaned != null && cleaned.contains("[redacted")) cleaned else text(value)
        }
        is Number, is Boolean -> value
        else -> text(value.toString())
    }

    companion object {
        // Token usage, token IDs and max_tokens are business diagnostics, not credentials.
        private val credential = Regex("(?i)(?:^|[_-])(?:api[_-]?key|password|passwd|secret|access[_-]?token|refresh[_-]?token|id[_-]?token|authorization|proxy[_-]?authorization|cookie|set[_-]?cookie|private[_-]?key)(?:$|[_-])|^(?:apiKey|accessToken|refreshToken|idToken|privateKey|clientSecret|token)$", RegexOption.IGNORE_CASE)
        private val assignment = Regex("""(?i)(?<![\w.-])(["']?(?:[\w.-]{1,80}[_-])?(?:api[_-]?key|password|passwd|secret|access[_-]?token|refresh[_-]?token|authorization|cookie|private[_-]?key|clientSecret|accessToken|refreshToken|token)["']?\s*[:=]\s*)(?:"(?:\\.|[^"\\])*"|'[^']*'|[^\s,;}]+)""")
        private val header = Regex("""(?im)\b(?:authorization|proxy-authorization|cookie|set-cookie)\s*:[^\r\n]+""")
        private val bearer = Regex("""(?i)\bBearer\s+[^\s",}]+""")
        private val key = Regex("""\b(?:sk-|gh[pousr]_|github_pat_|AKIA)[A-Za-z0-9_-]+""")
        private val pem = Regex("""(?s)-----BEGIN [^-]*PRIVATE KEY-----.*?-----END [^-]*PRIVATE KEY-----""")
    }
}
