package com.mindtravel.reduction.runtime.api.model

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.objects
import com.mindtravel.reduction.runtime.api.TextSanitizer
import com.mindtravel.reduction.runtime.api.stringOrNull
import org.json.JSONArray
import org.json.JSONObject

enum class Role(val wire: String) {
    SYSTEM("system"),
    USER("user"),
    ASSISTANT("assistant"),
    TOOL("tool");

    companion object {
        fun fromWire(value: String): Role =
            entries.firstOrNull { it.wire == value }
                ?: throw ApiException("未知消息角色：$value")
    }
}

data class ToolCall(
    val id: String,
    val name: String,
    val arguments: String
) {
    init {
        if (id.isBlank()) throw ApiException("工具调用 id 为空")
        if (name.isBlank()) throw ApiException("工具调用名称为空")
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", name)
            put("arguments", arguments)
        })
    }
}

/** A picture handed to the model to look at: its media type and the file itself, in base64. */
data class ChatImage(val name: String, val mediaType: String, val base64: String) {
    companion object {
        const val MAX_PER_MESSAGE = 4
        fun toolBatch(images: List<ChatImage>): List<ChatImage> {
            if (images.size > 8) throw ModelFailure(ModelFailureKind.INVALID_INPUT,"工具返回图片超过 8 张，请分批处理")
            return images
        }
        const val MAX_BASE64_CHARS = 6 * 1024 * 1024
        val KINDS = setOf("image/png", "image/jpeg", "image/webp", "image/gif")

        /**
         * Pictures as the page hands them over: a JSON list of {name, mediaType, base64}.
         * What is not a picture of a kind the model takes, or is too large, is left out.
         */
        fun listFromJson(raw: String): List<ChatImage> = runCatching {
            val list = JSONArray(raw)
            (0 until list.length()).mapNotNull { index ->
                val item = list.optJSONObject(index) ?: return@mapNotNull null
                val type = item.optString("mediaType")
                val data = item.optString("base64")
                if (type !in KINDS || data.isEmpty() || data.length > MAX_BASE64_CHARS) null
                else ChatImage(item.optString("name").ifBlank { "图片 ${index + 1}" }, type, data)
            }.take(MAX_PER_MESSAGE)
        }.getOrDefault(emptyList())
    }
}

data class ChatMessage(
    val role: Role,
    val content: String? = null,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    /** Pictures that go with a user message. The model is given the pictures themselves. */
    val images: List<ChatImage> = emptyList()
) {
    init {
        when (role) {
            Role.SYSTEM, Role.USER -> if (content.isNullOrBlank()) {
                throw ApiException("${role.wire} 消息缺少 content")
            }
            Role.TOOL -> if (toolCallId.isNullOrBlank() || content == null) {
                throw ApiException("tool 消息缺少 toolCallId 或 content")
            }
            Role.ASSISTANT -> if (content == null && toolCalls.isEmpty()) {
                throw ApiException("assistant 消息缺少 content 和 tool_calls")
            }
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("role", role.wire)
        when (role) {
            Role.ASSISTANT -> {
                if (content == null) put("content", JSONObject.NULL) else put("content", content)
                if (toolCalls.isNotEmpty()) {
                    put("tool_calls", JSONArray().apply {
                        toolCalls.forEach { put(it.toJson()) }
                    })
                }
            }
            Role.TOOL -> {
                put("content", content)
                put("tool_call_id", toolCallId)
            }
            else -> if (images.isEmpty()) {
                put("content", content)
            } else {
                // Text and pictures side by side, as the chat API takes them.
                put("content", JSONArray().apply {
                    put(JSONObject().put("type", "text").put("text", content))
                    for (image in images) {
                        put(
                            JSONObject().put("type", "image_url")
                                .put("image_url", JSONObject().put("url", "data:${image.mediaType};base64,${image.base64}"))
                        )
                    }
                })
            }
        }
    }

    companion object {
        fun fromJsonArray(raw: String): List<ChatMessage> {
            val array = try {
                JSONArray(raw)
            } catch (t: Throwable) {
                throw ApiException("消息格式错误", t)
            }
            val items = array.objects()
            if (items.isEmpty()) throw ApiException("消息为空")
            return items.map { item ->
                val role = Role.fromWire(item.stringOrNull("role") ?: throw ApiException("消息缺少 role"))
                when (role) {
                    Role.SYSTEM, Role.USER -> {
                        val content = item.stringOrNull("content")
                            ?.takeIf { it.isNotBlank() }
                            ?: throw ApiException("${role.wire} 消息缺少 content")
                        ChatMessage(role = role, content = content)
                    }
                    Role.ASSISTANT -> {
                        val content = item.stringOrNull("content")
                            ?.let(TextSanitizer::stripRepeatedNullPrefix)
                            ?.takeIf { it.isNotBlank() }
                        ChatMessage(role = role, content = content)
                    }
                    Role.TOOL -> throw ApiException("客户端不能提交 tool 消息")
                }
            }
        }
    }
}

enum class JsonType(val wire: String) { Text("string"), Boolean("boolean"), Integer("integer"), Number("number"), Object("object"), Array("array") }

/** One argument of a tool. [choices], when given, are the only values allowed. */
data class ToolParam(
    val name: String,
    val description: String,
    val required: Boolean = true,
    val choices: List<String> = emptyList(),
    val jsonType: JsonType = JsonType.Text,
    val fields: List<ToolParam> = emptyList(),
    val items: JsonType? = null,
    val otherTypes: List<JsonType> = emptyList(),
    val otherItemTypes: List<JsonType> = emptyList(),
    /** Optional JSON Schema alternatives for discriminated object arguments. */
    val alternatives: List<String> = emptyList()
)

private fun jsonTypeWire(type: JsonType, alternatives: List<JsonType>): Any =
    if (alternatives.isEmpty()) type.wire else JSONArray((listOf(type) + alternatives).distinct().map { it.wire })

private fun ToolParam.schema(): JSONObject = JSONObject().apply {
    if (alternatives.isNotEmpty()) put("oneOf",JSONArray(alternatives.map(::JSONObject)))
    put("type", jsonTypeWire(jsonType, otherTypes))
    put("description", description)
    if (choices.isNotEmpty()) put("enum", JSONArray(choices))
    if (jsonType == JsonType.Array) {
        val itemType = requireNotNull(items)
        require(fields.isEmpty() || itemType == JsonType.Object)
        put("items", JSONObject().put("type", jsonTypeWire(itemType, otherItemTypes)).apply { if (fields.isNotEmpty()) putFields(fields) })
    } else if (fields.isNotEmpty()) {
        require(jsonType == JsonType.Object)
        putFields(fields)
    }
}

private fun JSONObject.putFields(fields: List<ToolParam>) {
    put("properties", JSONObject().apply { for (field in fields) put(field.name, field.schema()) })
    put("required", JSONArray(fields.filter { it.required }.map { it.name }))
}

@ConsistentCopyVisibility
data class ToolSpec private constructor(
    val name: String,
    val description: String,
    val parameters: List<ToolParam>,
    private val supplied: String?
) {
    constructor(name: String, description: String, parameters: List<ToolParam>) :
        this(name, description, parameters, null)

    constructor(name: String, description: String, parameterName: String, parameterDescription: String) :
        this(name, description, listOf(ToolParam(parameterName, parameterDescription)))

    /** A provider declaration already includes its complete parameter schema. */
    val hasSuppliedDeclaration: Boolean get() = supplied != null

    init {
        if (supplied != null) {
            val function = JSONObject(supplied)
            require(parameters.isEmpty() && name == function.getString("name") &&
                description == (function.opt("description") as? String ?: "")) {
                "A supplied tool declaration must be updated through its complete JSON Schema"
            }
        }
    }

    /** Built-in role and workspace policies can refine their own descriptions and parameters. */
    fun copy(name: String = this.name, description: String = this.description, parameters: List<ToolParam> = this.parameters) =
        ToolSpec(name, description, parameters, supplied)

    private fun function(): JSONObject = supplied?.let(::JSONObject) ?: JSONObject()
        .put("name", name)
        .put("description", description)
        .put("parameters", JSONObject().put("type", "object").apply { putFields(parameters) })

    fun toJson(): JSONObject = JSONObject().put("type", "function").put("function", function())

    fun toResponsesJson(): JSONObject = function().put("type", "function").apply {
        if (!hasSuppliedDeclaration) put("strict", false)
    }

    companion object {
        private val functionName = Regex("[A-Za-z0-9_-]{1,64}")
        private val fields = setOf("name", "description", "parameters", "strict")

        /** Accept a complete function declaration from either wire format. This grants no execution capability. */
        fun fromDeclaration(declaration: JSONObject): ToolSpec {
            require(declaration.opt("type") == "function") { "Expected a function declaration" }
            val function = if (declaration.has("function")) {
                require(declaration.length() == 2) { "Unsupported tool envelope field" }
                declaration.optJSONObject("function") ?: throw IllegalArgumentException("Expected a function object")
            } else {
                JSONObject(declaration.toString()).apply { remove("type") }
            }
            require(function.keys().asSequence().all { it in fields }) { "Unsupported function declaration field" }
            val name = function.opt("name") as? String
            require(name != null && functionName.matches(name)) { "Invalid function name" }
            require(function.isNull("description") || function.opt("description") is String) { "Invalid function description" }
            require(function.isNull("strict") || function.opt("strict") is Boolean) { "Invalid strict flag" }
            require(function.isNull("parameters") || function.opt("parameters") is JSONObject) { "Expected a JSON Schema object" }
            return ToolSpec(name, function.opt("description") as? String ?: "", emptyList(), function.toString())
        }
    }
}

sealed interface ChatStreamEvent {
    data class Content(val text: String) : ChatStreamEvent
    data class ToolCallDelta(
        val index: Int,
        val id: String?,
        val name: String?,
        val arguments: String?
    ) : ChatStreamEvent
    data class Failure(val message: String) : ChatStreamEvent
    data class Finished(val reason: String?) : ChatStreamEvent
    data object Done : ChatStreamEvent
}
