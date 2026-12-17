package com.mindtravel.reduction.runtime.api.model

import com.mindtravel.reduction.runtime.api.HttpStatusException
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException

/** Whether a failed call can still have changed anything. The thrower or exit decides it, never the message. */
enum class ToolFailureEffect(val label: String) {
    NOT_EXECUTED("没有执行"),
    POSSIBLY_PARTIAL("可能已部分执行");

    companion object {
        fun fromCode(code: String): ToolFailureEffect = when (code) {
            "permission", "denied", "invalid_arguments", "not_found", "not_configured", "not_installed",
            "expired", "login_required", "login_cancelled", "version_conflict", "cli_unavailable",
            "executor_unavailable", "cancelled" -> NOT_EXECUTED
            else -> POSSIBLY_PARTIAL
        }
    }
}

/** The one structured answer to "what went wrong" that a failed tool call can give the model. */
sealed interface ToolFailureCause {
    data class MissingRequired(val field: String) : ToolFailureCause
    data class UnknownField(val fields: List<String>) : ToolFailureCause
    data class WrongType(val field: String, val expected: String) : ToolFailureCause
    data class Reason(val text: String) : ToolFailureCause
}

/** A thrower that already knows its code, whether it ran, and an optional structured argument problem. */
interface ToolFailureProblem {
    val code: String
    val effect: ToolFailureEffect
    val problem: ToolFailureCause?
}

/** Argument validation failed before the tool could run. */
class InvalidToolArguments(message: String, override val problem: ToolFailureCause?) :
    IllegalArgumentException(message), ToolFailureProblem {
    override val code: String get() = "invalid_arguments"
    override val effect: ToolFailureEffect get() = ToolFailureEffect.NOT_EXECUTED
}

/**
 * The one component that turns a failed tool call into the text the model reads. Every answer
 * says what went wrong, whether the step ran, and only when mechanical how to fix it.
 */
object ToolFailures {
    const val PREFIX_ID = "runtime/tool/failure/prefix"
    private const val MAX_FIELDS_LISTED = 12

    private val header = Regex(
        "(?i)\\b(authorization|proxy-authorization|api[-_]?key|x-api-key|token|secret|password)\\b\\s*[:=]\\s*([^\\s,;]+)"
    )
    private val bearer = Regex("(?i)\\bbearer\\s+[\\w.~+/=-]+")

    private val lock = Any()
    private val lastCauseByTool = HashMap<String, String>()
    private val consecutiveByTool = HashMap<String, Int>()

    fun schemaOf(spec: ToolSpec?): JSONObject? =
        spec?.toJson()?.optJSONObject("function")?.optJSONObject("parameters")

    fun text(tool: String, cause: ToolFailureCause, effect: ToolFailureEffect, schema: JSONObject? = null): String {
        val where = where(cause)
        val fix = fix(cause, schema)
        val base = buildString {
            append(ModelText.text("runtime/tool/failure/prefix"))
            append(where)
            if (!endsSentence(where)) append('。')
            append(effect.label)
            if (fix != null) {
                append('；')
                append(fix)
            }
        }
        val declaration = if (secondConsecutive(tool, causeKey(cause), schema)) declarationLine(schema) else null
        return if (declaration != null) base + "\n" + declaration else base
    }

    fun textFor(error: Throwable, tool: String, schema: JSONObject? = null): String {
        if (error is ToolFailureProblem) {
            val cause = error.problem ?: ToolFailureCause.Reason(error.message?.takeIf(String::isNotBlank) ?: error.code)
            return text(tool, cause, error.effect, schema)
        }
        val effect: ToolFailureEffect
        val cause: ToolFailureCause
        when (error) {
            is FileNotFoundException, is NoSuchFileException -> {
                effect = ToolFailureEffect.NOT_EXECUTED
                cause = ToolFailureCause.Reason(error.message?.takeIf(String::isNotBlank) ?: "目标不存在")
            }
            is AccessDeniedException, is SecurityException -> {
                effect = ToolFailureEffect.NOT_EXECUTED
                cause = ToolFailureCause.Reason(error.message?.takeIf(String::isNotBlank) ?: "没有权限")
            }
            is NetworkException, is IOException -> {
                effect = ToolFailureEffect.POSSIBLY_PARTIAL
                cause = ToolFailureCause.Reason(error.message?.takeIf(String::isNotBlank) ?: error.javaClass.simpleName)
            }
            is HttpStatusException -> {
                effect = ToolFailureEffect.POSSIBLY_PARTIAL
                cause = ToolFailureCause.Reason(error.message?.takeIf(String::isNotBlank) ?: "HTTP ${error.status}")
            }
            is IllegalArgumentException, is JSONException -> {
                effect = ToolFailureEffect.NOT_EXECUTED
                cause = ToolFailureCause.Reason(error.message?.takeIf(String::isNotBlank) ?: "参数不符合要求")
            }
            else -> {
                effect = ToolFailureEffect.POSSIBLY_PARTIAL
                cause = ToolFailureCause.Reason(error.message?.takeIf(String::isNotBlank) ?: error.javaClass.simpleName)
            }
        }
        return text(tool, cause, effect, schema)
    }

    fun unknownTool(name: String): String =
        text(name, ToolFailureCause.Reason(ModelText.text("runtime/tool/unknown_tool", "name" to name)),
            ToolFailureEffect.NOT_EXECUTED)

    fun describe(cause: ToolFailureCause): String = where(cause)

    fun codeFor(error: Throwable): String = when (error) {
        is ToolFailureProblem -> error.code
        is FileNotFoundException, is NoSuchFileException -> "not_found"
        is AccessDeniedException -> "permission"
        is NetworkException, is IOException -> "network"
        is HttpStatusException -> "http_${error.status}"
        is SecurityException -> "permission"
        is IllegalArgumentException, is JSONException -> "invalid_arguments"
        else -> "tool_failure"
    }

    fun redact(text: String): String =
        text.replace(bearer, "Bearer <redacted>").replace(header) { "${it.groupValues[1]}: <redacted>" }

    fun reset(tool: String) {
        synchronized(lock) {
            lastCauseByTool.remove(tool)
            consecutiveByTool.remove(tool)
        }
    }

    fun resetAll() {
        synchronized(lock) {
            lastCauseByTool.clear()
            consecutiveByTool.clear()
        }
    }

    private fun where(cause: ToolFailureCause): String = when (cause) {
        is ToolFailureCause.MissingRequired -> "缺少必填字段 ${cause.field}"
        is ToolFailureCause.UnknownField -> "不认识的字段 ${cause.fields.joinToString("、")}"
        is ToolFailureCause.WrongType -> "字段 ${cause.field} 类型应为 ${cause.expected}"
        is ToolFailureCause.Reason -> redact(cause.text.ifBlank { "工具失败" })
    }

    private fun fix(cause: ToolFailureCause, schema: JSONObject?): String? = when (cause) {
        is ToolFailureCause.UnknownField -> availableFields(schema)?.let { "可用字段：$it" }
        else -> null
    }

    private fun availableFields(schema: JSONObject?): String? {
        val properties = schema?.optJSONObject("properties") ?: return null
        val names = properties.keys().asSequence().toList()
        if (names.isEmpty()) return null
        val listed = if (names.size > MAX_FIELDS_LISTED) {
            val required = schema.optJSONArray("required") ?: JSONArray()
            (0 until required.length()).mapNotNull { required.optString(it).takeIf(String::isNotEmpty) }
                .filter { it in names }
        } else names
        return listed.takeIf { it.isNotEmpty() }?.joinToString("、")
    }

    private fun declarationLine(schema: JSONObject?): String? {
        val properties = schema?.optJSONObject("properties") ?: return null
        if (properties.length() == 0) return "无参数"
        val required = schema.optJSONArray("required")
        val requiredNames = if (required == null) emptyList()
            else (0 until required.length()).mapNotNull { required.optString(it).takeIf(String::isNotEmpty) }
        val types = properties.keys().asSequence().joinToString("、") { name ->
            "$name=${typeText(properties.opt(name))}"
        }
        return "必填字段：${requiredNames.joinToString("、").ifEmpty { "无" }}；字段类型：$types"
    }

    private fun typeText(property: Any?): String {
        val objectValue = property as? JSONObject ?: return "any"
        return when (val type = objectValue.opt("type")) {
            is String -> type
            is JSONArray -> (0 until type.length()).joinToString("|") { type.optString(it) }
            else -> when {
                objectValue.has("properties") -> "object"
                objectValue.has("items") -> "array"
                else -> "any"
            }
        }
    }

    private fun causeKey(cause: ToolFailureCause): String = when (cause) {
        is ToolFailureCause.MissingRequired -> "missing:${cause.field}"
        is ToolFailureCause.UnknownField -> "unknown:" + cause.fields.sorted().joinToString(",")
        is ToolFailureCause.WrongType -> "type:${cause.field}:${cause.expected}"
        is ToolFailureCause.Reason -> "reason:" + redact(cause.text)
    }

    private fun secondConsecutive(tool: String, causeKey: String, schema: JSONObject?): Boolean {
        if (schema == null) return false
        return synchronized(lock) {
            val count = if (lastCauseByTool[tool] == causeKey) (consecutiveByTool[tool] ?: 1) + 1 else 1
            lastCauseByTool[tool] = causeKey
            consecutiveByTool[tool] = count
            count == 2
        }
    }

    private fun endsSentence(text: String): Boolean =
        text.isNotEmpty() && text.last() in "。！？.!?"
}
