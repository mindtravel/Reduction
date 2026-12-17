package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject

/**
 * Opens Settings at the connect-accounts block. It only shows and locates the interface: the
 * person still signs in, installs and types keys themselves. Read-only and repeatable.
 */
class SettingsGuideTool(private val openSettings: (String) -> Boolean) : ChatTool {
    override val metadata = CapabilityMetadata(risk = CapabilityRisk.READ, provider = CapabilityProvider.WORKSPACE)

    override val spec = ToolSpec(
        "open_settings",
        "打开设置里的「连接账号」，把界面定位到要处理的那一行。用户问怎么登录、安装或配置 Outlook 邮件、小红书、公众号订阅、本机订阅账号，或者说找不到设置账号的地方时使用。" +
            "target 填那一行的名称或标识（例如 Outlook 邮件、小红书、本机订阅），也可以写 outlook、xhs 这样的简称；留空或填 connect 定位到整个「连接账号」；用户要选模型时填 roles 打开角色模型设置。" +
            "这个工具只打开并定位界面，不会替用户登录、不会填写密钥、不会安装或修改任何设置；回复时请告诉用户本人在界面上完成哪一步。",
        listOf(ToolParam(
            "target",
            "要定位的「连接账号」行名称或标识，例如 Outlook 邮件、小红书、本机订阅；留空定位到整个「连接账号」，填 roles 定位到角色模型。",
            required = false
        ))
    )

    override fun execute(argumentsJson: String): String {
        val arguments = try {
            JSONObject(argumentsJson)
        } catch (_: Exception) {
            throw ToolProblem("invalid_arguments", "参数不是有效的 JSON 对象")
        }
        val value = arguments.opt("target")
        if (value != null && value !== JSONObject.NULL && value !is String) {
            throw ToolProblem("invalid_arguments", "target 必须是文本")
        }
        val target = (value as? String).orEmpty().trim()
        if (target.length > 80) throw ToolProblem("invalid_arguments", "target 过长")
        if (!openSettings(target)) {
            return "设置正在保存，没能打开，请稍后再试。请让用户稍后自己打开设置查看；我没有替用户登录，也没有修改任何设置。"
        }
        val where = when {
            target == "roles" -> "角色模型"
            target.isEmpty() -> "「连接账号」"
            else -> "「连接账号」里与「$target」对应的行"
        }
        return "已打开设置并定位到${where}。请用户本人在界面上查看、登录或填写密钥；我没有替用户登录，也没有修改任何设置。"
    }

    override fun describe(argumentsJson: String): String =
        runCatching { JSONObject(argumentsJson).optString("target").trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() }?.let { "打开设置并定位到「$it」" } ?: "打开设置的「连接账号」"
}
