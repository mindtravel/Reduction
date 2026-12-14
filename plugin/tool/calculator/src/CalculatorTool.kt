package com.mindtravel.reduction.plugin.tool.calculator

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.api.stringOrNull
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

class CalculatorTool : ChatTool {
    override val metadata = CapabilityMetadata(risk = CapabilityRisk.READ)
    override val spec = ToolSpec(
        name = "calculator",
        description = ModelText.text("tool/calculator/description"),
        parameterName = "expression",
        parameterDescription = "要计算的数学表达式"
    )

    override fun describe(argumentsJson: String): String =
        "计算：" + JSONObject(argumentsJson).stringOrNull("expression").orEmpty().trim()

    override fun execute(argumentsJson: String): String {
        val expression = JSONObject(argumentsJson).stringOrNull("expression")?.trim().orEmpty()
        if (expression.isBlank()) return "计算失败：expression 为空"
        return Calculator.evaluate(expression)
    }
}
