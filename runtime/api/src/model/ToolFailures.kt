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

/**
 * Whether a failed call changed anything. Only the exit that knows says so: a guess here would make
 * the model repeat a step that already ran, so the default says nothing.
 */
enum class ToolFailureEffect(val label: String) {
    UNKNOWN(""),
    NOT_EXECUTED("没有执行"),
    POSSIBLY_PARTIAL("可能已部分执行")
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


    fun schemaOf(spec: ToolSpec?): JSONObject? =
        spec?.toJson()?.optJSONObject("function")?.optJSONObject("parameters")

    fun text(tool: String, cause: ToolFailureCause, effect: ToolFailureEffect, schema: JSONObject? = null): String {
        val where = where(cause)
        val fix = fix(cause, schema)
        val base = buildString {
            append(ModelText.text("runtime/tool/failure/prefix"))
            append(where)
            if (effect.label.isNotEmpty() || fix != null) {
                if (!endsSentence(where)) append('。')
                append(effect.label)
                if (fix != null) {
                    if (effect.label.isNotEmpty()) append('；')
                    append(fix)
                }
            }
        }
        return base
    }

    fun textFor(error: Throwable, tool: String, schema: JSONObject? = null): String {
        if (error is ToolFailureProblem) {
            val cause = error.problem ?: ToolFailureCause.Reason(error.message?.takeIf(String::isNotBlank) ?: error.code)
            return text(tool, cause, error.effect, schema)
        }
        val cause = ToolFailureCause.Reason(error.message?.takeIf(String::isNotBlank) ?: when (error) {
            is FileNotFoundException, is NoSuchFileException -> "目标不存在"
            is AccessDeniedException, is SecurityException -> "没有权限"
            is HttpStatusException -> "HTTP ${error.status}"
            is IllegalArgumentException, is JSONException -> "参数不符合要求"
            else -> error.javaClass.simpleName
        })
        val effect = ToolFailureEffect.UNKNOWN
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

    private fun endsSentence(text: String): Boolean =
        text.isNotEmpty() && text.last() in "。！？.!?"
}
