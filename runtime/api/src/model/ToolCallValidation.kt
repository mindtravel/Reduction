package com.mindtravel.reduction.runtime.api.model



import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** One declared call whose arguments cannot make it executable; the model receives it as that tool's failure. */
data class InvalidToolCall(val call: ToolCall, val failure: ModelFailure)

/** Required output absence is the caller's correction policy; invalid calls are never executable. */
fun validateModelCalls(calls: List<ToolCall>, tools: List<ToolSpec>, requirement: ToolRequirement, previousMessages: List<ChatMessage> = emptyList()) {
    inspectModelCalls(calls, tools, requirement, previousMessages).firstOrNull()?.let { throw it.failure }
}

/**
 * Reject response-level protocol violations and collect per-call argument problems instead of
 * throwing on the first one. A declared tool with unusable arguments is that tool's error.
 */
fun inspectModelCalls(calls: List<ToolCall>, tools: List<ToolSpec>, requirement: ToolRequirement,
                      previousMessages: List<ChatMessage> = emptyList()): List<InvalidToolCall> {
    validateModelCallEnvelope(calls, tools, requirement, previousMessages)
    val declarations = tools.associateBy { it.name }
    val invalid = mutableListOf<InvalidToolCall>()
    for (call in calls) {
        val schema = declarations.getValue(call.name).toJson().getJSONObject("function").optJSONObject("parameters")
        ToolArguments.checkSchema(schema)
        val value = try {
            val reader = JSONTokener(call.arguments)
            (reader.nextValue() as? JSONObject)?.takeIf { reader.nextClean() == '\u0000' }
                ?: throw IllegalArgumentException("Expected one JSON object")
        } catch (failure: Exception) {
            val text = ToolFailures.text(call.name, ToolFailureCause.Reason("参数不是完整的 JSON 对象"),
                ToolFailureEffect.NOT_EXECUTED, schema)
            invalid += InvalidToolCall(call, ModelFailure(ModelFailureKind.INVALID_OUTPUT, text, failure))
            continue
        }
        try {
            ToolArguments.validate(schema, value, call.name)
        } catch (failure: InvalidToolArguments) {
            val text = ToolFailures.textFor(failure, call.name, schema)
            invalid += InvalidToolCall(call, ModelFailure(ModelFailureKind.INVALID_OUTPUT, text, failure))
        }
    }
    return invalid
}

/** Violations that belong to the whole response and cannot be attributed to one call. */
fun validateModelCallEnvelope(calls: List<ToolCall>, tools: List<ToolSpec>, requirement: ToolRequirement,
                              previousMessages: List<ChatMessage> = emptyList()) {
    val declarations = tools.associateBy { it.name }
    if (declarations.size != tools.size) throw ModelFailure(ModelFailureKind.INVALID_INPUT, "工具声明包含重复名称")
    if (requirement == ToolRequirement.NONE && calls.isNotEmpty()) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "当前请求未声明可执行工具")
    val seen = previousMessages.flatMap { it.toolCalls }.mapTo(mutableSetOf()) { it.id }
    for (call in calls) {
        if (!seen.add(call.id)) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型返回重复的工具调用 ID")
        if (call.name !in declarations) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型调用了未声明的工具：${call.name}")
    }
}

/** Validate the declared argument schema before a host tool can have an effect. */
object ToolArguments {
    private val keywords = setOf("type", "properties", "required", "additionalProperties", "patternProperties",
        "items", "prefixItems", "minItems", "maxItems", "uniqueItems", "contains", "minContains", "maxContains",
        "minProperties", "maxProperties", "dependentRequired", "enum", "const", "anyOf", "oneOf", "allOf", "not",
        "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "multipleOf", "minLength", "maxLength", "pattern",
        "\$ref", "\$defs", "definitions", "\$id", "\$schema", "\$comment", "title", "description", "default", "examples",
        "deprecated", "readOnly", "writeOnly")

    fun checkSchema(schema: JSONObject?) {
        if (schema == null) return
        fun visit(node: Any?, depth: Int) {
            if (node is Boolean) return
            if (node !is JSONObject || depth > 64) throw ModelFailure(ModelFailureKind.UNSUPPORTED, "工具声明不是可验证的 JSON Schema")
            val unknown = node.keys().asSequence().firstOrNull { it !in keywords }
            if (unknown != null) throw ModelFailure(ModelFailureKind.UNSUPPORTED, "工具参数约束尚不支持：$unknown")
            val types = setOf("object", "array", "string", "boolean", "null", "number", "integer")
            if (node.has("type")) {
                val type = node.get("type")
                val valid = type is String && type in types || type is JSONArray && type.length() > 0 &&
                    (0 until type.length()).all { type.opt(it) is String && type.getString(it) in types }
                if (!valid) throw ModelFailure(ModelFailureKind.UNSUPPORTED, "工具参数类型声明无效")
            }
            for (key in listOf("properties", "patternProperties", "\$defs", "definitions", "dependentRequired"))
                if (node.has(key) && node.opt(key) !is JSONObject) throw ModelFailure(ModelFailureKind.INVALID_INPUT, "工具参数结构声明无效：$key")
            for (key in listOf("required", "enum", "anyOf", "oneOf", "allOf", "prefixItems"))
                if (node.has(key) && node.opt(key) !is JSONArray) throw ModelFailure(ModelFailureKind.INVALID_INPUT, "工具参数列表声明无效：$key")
            node.optJSONArray("required")?.let { required ->
                if ((0 until required.length()).any { required.opt(it) !is String })
                    throw ModelFailure(ModelFailureKind.INVALID_INPUT, "工具必需参数名无效")
            }
            for (key in listOf("properties", "patternProperties", "\$defs", "definitions")) node.optJSONObject(key)?.let { group ->
                group.keys().forEach { visit(group.get(it), depth + 1) }
            }
            for (key in listOf("items", "contains", "additionalProperties", "not")) if (node.has(key)) visit(node.get(key), depth + 1)
            for (key in listOf("anyOf", "oneOf", "allOf", "prefixItems")) node.optJSONArray(key)?.let { group ->
                for (i in 0 until group.length()) visit(group.get(i), depth + 1)
            }
            node.optString("\$ref").takeIf(String::isNotEmpty)?.let { ref ->
                if (!ref.startsWith("#/")) throw ModelFailure(ModelFailureKind.UNSUPPORTED, "工具约束只支持当前声明内的引用")
                var target: Any = schema
                for (part in ref.removePrefix("#/").split('/')) target = (target as? JSONObject)?.opt(part.replace("~1", "/").replace("~0", "~"))
                    ?: throw ModelFailure(ModelFailureKind.INVALID_INPUT, "工具参数引用不存在")
            }
            node.optString("pattern").takeIf(String::isNotEmpty)?.let { pattern ->
                try { Regex(pattern) } catch (failure: Exception) { throw ModelFailure(ModelFailureKind.UNSUPPORTED, "工具参数正则表达式无效", failure) }
            }
        }
        visit(schema, 0)
    }

    fun validate(schema: JSONObject?, value: JSONObject, tool: String) {
        if (schema == null) return
        fun same(a: Any?, b: Any?): Boolean = when {
            a is JSONObject && b is JSONObject -> a.similar(b)
            a is JSONArray && b is JSONArray -> a.similar(b)
            a is Number && b is Number -> a.toString().toBigDecimal().compareTo(b.toString().toBigDecimal()) == 0
            else -> a == b
        }
        fun typed(type: String, item: Any?): Boolean = when (type) {
            "object" -> item is JSONObject
            "array" -> item is JSONArray
            "string" -> item is String
            "boolean" -> item is Boolean
            "null" -> item == null || item === JSONObject.NULL
            "number" -> item is Number && item.toDouble().isFinite()
            "integer" -> item is Number && item.toDouble().isFinite() && item.toString().toBigDecimal().stripTrailingZeros().scale() <= 0
            else -> throw ModelFailure(ModelFailureKind.UNSUPPORTED, "工具参数类型尚不支持：$type")
        }
        fun typeText(type: Any?): String = when (type) {
            is String -> type
            is JSONArray -> (0 until type.length()).joinToString("|") { type.optString(it) }
            else -> type?.toString() ?: "unknown"
        }
        // The first reason found is the deepest one; it is told to the model so one retry can fix the call.
        var problem: ToolFailureCause? = null
        fun no(cause: ToolFailureCause): Boolean { if (problem == null) problem = cause; return false }
        fun joinField(prefix: String, field: String): String = when {
            field.isEmpty() -> prefix
            prefix.isEmpty() -> field
            field.startsWith("[") -> prefix + field
            else -> "$prefix.$field"
        }
        fun prefixed(prefix: String, cause: ToolFailureCause): ToolFailureCause = when (cause) {
            is ToolFailureCause.MissingRequired -> ToolFailureCause.MissingRequired(joinField(prefix, cause.field))
            is ToolFailureCause.WrongType -> ToolFailureCause.WrongType(joinField(prefix, cause.field), cause.expected)
            is ToolFailureCause.UnknownField -> ToolFailureCause.UnknownField(cause.fields.map { joinField(prefix, it) })
            is ToolFailureCause.Reason -> ToolFailureCause.Reason("字段 $prefix ${cause.text}")
        }
        fun current(): ToolFailureCause = problem ?: ToolFailureCause.Reason("值不符合声明")
        fun check(rule: Any, item: Any?, depth: Int): Boolean {
            if (depth > 128) return false
            if (rule is Boolean) return rule
            val s = rule as? JSONObject ?: return false
            if (s.has("\$ref")) {
                var target: Any = schema
                for (part in s.getString("\$ref").removePrefix("#/").split('/')) {
                    target = (target as? JSONObject)?.opt(part.replace("~1", "/").replace("~0", "~")) ?: return false
                }
                if (!check(target, item, depth + 1)) return false
            }
            if (s.has("type")) {
                val type = s.get("type")
                val matches = if (type is JSONArray) (0 until type.length()).any { typed(type.getString(it), item) }
                    else typed(type as? String ?: return false, item)
                if (!matches) return no(ToolFailureCause.WrongType("", typeText(type)))
            }
            s.optJSONArray("enum")?.let { choices -> if ((0 until choices.length()).none { same(choices.get(it), item) }) return false }
            if (s.has("const") && !same(s.get("const"), item)) return false
            for (key in listOf("anyOf", "oneOf", "allOf")) s.optJSONArray(key)?.let { alternatives ->
                val count = (0 until alternatives.length()).count { check(alternatives.get(it), item, depth + 1) }
                if (key == "anyOf" && count == 0 || key == "oneOf" && count != 1 || key == "allOf" && count != alternatives.length()) return false
            }
            if (s.has("not") && check(s.get("not"), item, depth + 1)) return false
            if (item is JSONObject) {
                if (s.has("minProperties") && item.length() < s.getInt("minProperties") || s.has("maxProperties") && item.length() > s.getInt("maxProperties")) return false
                s.optJSONArray("required")?.let { required -> for (i in 0 until required.length()) if (!item.has(required.getString(i))) return no(ToolFailureCause.MissingRequired(required.getString(i))) }
                s.optJSONObject("dependentRequired")?.let { dependencies -> dependencies.keys().forEach { key ->
                    if (item.has(key)) { val required = dependencies.getJSONArray(key); for (i in 0 until required.length()) if (!item.has(required.getString(i))) return false }
                } }
                val properties = s.optJSONObject("properties") ?: JSONObject()
                val patterns = s.optJSONObject("patternProperties") ?: JSONObject()
                val unknown = mutableListOf<String>()
                for (name in item.keys()) {
                    var matched = properties.has(name)
                    if (matched && !check(properties.get(name), item.get(name), depth + 1)) {
                        problem = prefixed(name, current()); return false
                    }
                    for (pattern in patterns.keys()) if (Regex(pattern).containsMatchIn(name)) {
                        matched = true
                        if (!check(patterns.get(pattern), item.get(name), depth + 1)) { problem = prefixed(name, current()); return false }
                    }
                    if (!matched && s.has("additionalProperties") && !check(s.get("additionalProperties"), item.get(name), depth + 1)) {
                        if (problem == null) unknown += name else { problem = prefixed(name, current()); return false }
                    }
                }
                if (unknown.isNotEmpty()) return no(ToolFailureCause.UnknownField(unknown))
            }
            if (item is JSONArray) {
                if (s.has("minItems") && item.length() < s.getInt("minItems") || s.has("maxItems") && item.length() > s.getInt("maxItems")) return false
                val prefix = s.optJSONArray("prefixItems")
                for (i in 0 until item.length()) {
                    val ruleAt = if (prefix != null && i < prefix.length()) prefix.get(i) else s.opt("items")
                    if (ruleAt != null && !check(ruleAt, item.get(i), depth + 1)) {
                        problem = prefixed("[${i + 1}]", current()); return false
                    }
                    if (s.optBoolean("uniqueItems")) for (earlier in 0 until i) if (same(item.get(earlier), item.get(i))) return false
                }
                if (s.has("contains")) {
                    val count = (0 until item.length()).count { check(s.get("contains"), item.get(it), depth + 1) }
                    if (count < s.optInt("minContains", 1) || count > s.optInt("maxContains", Int.MAX_VALUE)) return false
                }
            }
            if (item is String) {
                val length = item.codePointCount(0, item.length)
                if (s.has("minLength") && length < s.getInt("minLength") || s.has("maxLength") && length > s.getInt("maxLength")) return false
                if (s.has("pattern") && !Regex(s.getString("pattern")).containsMatchIn(item)) return false
            }
            if (item is Number) {
                val n = item.toString().toBigDecimal()
                for (key in listOf("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum")) if (s.has(key)) {
                    val bound = s.get(key).toString().toBigDecimal()
                    if (key == "minimum" && n < bound || key == "maximum" && n > bound || key == "exclusiveMinimum" && n <= bound || key == "exclusiveMaximum" && n >= bound) return false
                }
                if (s.has("multipleOf")) {
                    val multiple = s.get("multipleOf").toString().toBigDecimal()
                    if (multiple.signum() <= 0 || n.remainder(multiple).signum() != 0) return false
                }
            }
            return true
        }
        if (!check(schema, value, 0)) {
            val cause = problem ?: ToolFailureCause.Reason("值不符合声明")
            throw InvalidToolArguments(ToolFailures.describe(cause), cause)
        }
    }
}
