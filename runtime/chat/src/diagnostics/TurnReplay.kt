package com.mindtravel.reduction.runtime.chat.diagnostics

import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.api.workflow.TaskRunAllocation
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** One append-only stream per invocation. The task index is written by the ledger that assigns the number. */
class TurnReplay(private val directory: File) {
    companion object {
        fun allocated(number: Int, launcher: String) = TaskRunAllocation.allocated(number, launcher)
        private val credential = Regex("""(?i)(?:api[_-]?key|password|passwd|secret|token|authorization|cookie|private[_-]?key)""")
        private val assignment = Regex("""(?i)(["']?[\w.-]*(?:api[_-]?key|password|passwd|secret|token|authorization|cookie)["']?\s*[:=]\s*)(?:"(?:\\.|[^"\\])*"|'[^']*'|[^\s,;}]+)""")
        private val header = Regex("""(?im)\b(?:authorization|proxy-authorization|cookie|set-cookie)\s*:[^\r\n]+""")
        private val bearer = Regex("""(?i)\bBearer\s+[^\s",}]+""")
        private val key = Regex("""\b(?:sk-|gh[pousr]_|github_pat_|AKIA)[A-Za-z0-9_-]+""")
        private val pem = Regex("""(?s)-----BEGIN [^-]*PRIVATE KEY-----.*?-----END [^-]*PRIVATE KEY-----""")
    }

    class Redactor(private val apiKey: String) {
        private fun clean(value: String): String {
            val text = if (apiKey.isBlank()) value else value.replace(apiKey, "[redacted]")
            return assignment.replace(key.replace(bearer.replace(header.replace(pem.replace(text, "[redacted]"), "[redacted header]"), "Bearer [redacted]"), "[redacted]")) {
                it.groupValues[1] + "[redacted]"
            }
        }
        fun safe(value: Any): Any = when (value) {
            is JSONObject -> JSONObject().also { out -> value.keys().forEach { k ->
                out.put(clean(k), if (credential.containsMatchIn(k)) "[redacted]" else safe(value.get(k)))
            } }
            is JSONArray -> JSONArray().also { out -> for (i in 0 until value.length()) out.put(safe(value.get(i))) }
            is String -> {
                // Tool arguments and card/report payloads are frequently JSON encoded inside a string.
                val t = value.trimStart()
                val nested = when {
                    t.startsWith("{") -> runCatching { JSONObject(value) }.getOrNull()
                    t.startsWith("[") -> runCatching { JSONArray(value) }.getOrNull()
                    else -> null
                }
                val scrubbed = nested?.let { safe(it).toString() }
                if (scrubbed != null && scrubbed.contains("[redacted")) scrubbed else clean(value)
            }
            else -> value
        }
    }

    fun begin(request: ChatRequest) = Turn(request.turnId, request.apiKey).also { turn ->
        request.relatedRuns.distinct().forEach { turn.link(it, "") }
    }

    inner class Turn(private val session: String, private val apiKey: String) {
        private val scrub = Redactor(apiKey)
        private val id = UUID.randomUUID().toString()
        private val file = File(directory, "turns/$id.jsonl")
        fun event(type: String, round: Int, data: JSONObject) {
            val row = JSONObject().put("type", type).put("round", round).put("at", System.currentTimeMillis())
                .put("turn", id).put("session", scrub.safe(session)).put("data", scrub.safe(data))
            write {
                file.parentFile.mkdirs()
                file.appendText(row.toString() + "\n")
            }
        }
        fun request(round: Int, attempt: Int, req: ChatRequest) {
            val messages = req.messages.map { msg ->
                msg.copy(images = emptyList()).toJson().also { obj ->
                    if (msg.images.isNotEmpty()) obj.put("images", JSONArray(msg.images.map {
                        val digest = MessageDigest.getInstance("SHA-256").digest(it.base64.toByteArray(Charsets.US_ASCII))
                        JSONObject().put("name", it.name).put("type", it.mediaType)
                            .put("base64Sha256", digest.joinToString("") { b -> "%02x".format(b) })
                    }))
                }
            }
            event("request", round, JSONObject().put("attempt", attempt).put("model", req.model)
                .put("messages", JSONArray(messages)).put("temperature", req.temperature)
                .put("tools", JSONArray(req.tools.map { it.toJson() })))
        }
        fun link(number: Int, launcher: String) {
            val index = File(directory, "tasks/$number/$id.json")
            write {
                index.parentFile.mkdirs()
                index.writeText(JSONObject().put("turn", id).put("task", number).put("launcher", launcher).toString())
            }
        }
        private fun write(action: () -> Unit) {
            try { action() } catch (e: java.io.IOException) {
                com.mindtravel.reduction.logging.diagnostics.Logs.add("Turn replay write failed: " + e.javaClass.simpleName)
            }
        }
        fun <T> executing(block: () -> T): T {
            return TaskRunAllocation.observe(::link, block)
        }
    }
}
