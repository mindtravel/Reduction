package com.mindtravel.reduction.plugin.tool.calculator

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.api.stringOrNull
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

class CalculatorTool : ChatTool {
    override val spec = ToolSpec(
        name = "calculator",
        description = "精确计算数学表达式。支持 + - * / % ^、括号、sqrt、sin、cos、tan、log、ln、abs、pi、e；三角函数使用弧度。",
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
