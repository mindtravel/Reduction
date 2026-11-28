package com.mindtravel.reduction.feature.sync

import com.mindtravel.reduction.feature.chat.model.tools.ScopedAssistantTool
import com.mindtravel.reduction.core.tool.ToolExecution
import com.mindtravel.reduction.feature.chat.model.tools.DelegateTaskTool
import com.mindtravel.reduction.model.chat.JsonType
import com.mindtravel.reduction.model.chat.ToolParam
import com.mindtravel.reduction.model.chat.ToolSpec
import org.json.JSONArray
import org.json.JSONObject

/** The paired desktop declares this capability and checks its scope again on every invocation. */
internal class PhoneAssistantTool(
    function: JSONObject,
    private val verifyScope: () -> Unit,
    private val invokeOnDesktop: (JSONObject) -> ToolExecution
) : ScopedAssistantTool {
    override val spec: ToolSpec

    init {
        require(function.getString("name") == DelegateTaskTool.NAME)
        spec = ToolSpec(DelegateTaskTool.NAME, function.getString("description"),
            fields(function.getJSONObject("parameters"), 0))
    }

    override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
    override fun checkAccess() = verifyScope()
    override fun executeWithOutcome(argumentsJson: String) = invokeOnDesktop(JSONObject(argumentsJson))

    private fun fields(schema: JSONObject, depth: Int): List<ToolParam> {
        require(depth <= 4 && schema.getString("type") == JsonType.Object.wire)
        val properties = schema.optJSONObject("properties") ?: return emptyList()
        val required = strings(schema.optJSONArray("required")).toSet()
        require(properties.length() <= 64 && required.all(properties::has))
        return properties.keys().asSequence().map { name ->
            val property = properties.getJSONObject(name)
            val type = jsonType(property)
            val items = if (type == JsonType.Array) property.getJSONObject("items") else null
            val itemType = items?.let(::jsonType)
            val nested = when {
                type == JsonType.Object -> fields(property, depth + 1)
                itemType == JsonType.Object -> fields(requireNotNull(items), depth + 1)
                else -> emptyList()
            }
            ToolParam(name, property.getString("description"), name in required,
                strings(property.optJSONArray("enum")), type, nested, itemType)
        }.toList()
    }

    private fun jsonType(schema: JSONObject) = JsonType.entries.single { it.wire == schema.getString("type") }
    private fun strings(array: JSONArray?) = if (array == null) emptyList() else (0 until array.length()).map(array::getString)
}
