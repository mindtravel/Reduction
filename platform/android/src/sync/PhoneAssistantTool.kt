package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.runtime.loading.tool.ScopedAssistantTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAssistantProtocol
import org.json.JSONObject
import org.json.JSONTokener

/** Executes only the authenticated desktop's new conversation tool declarations. */
internal class PhoneAssistantTool(
    declaration: JSONObject,
    workspaceProtocol: String,
    private val verifyScope: () -> Unit,
    private val invokeOnDesktop: (JSONObject) -> ToolExecution
) : ScopedAssistantTool {
    override val spec: ToolSpec
    private val projects: Set<String>
    private val argumentsAllowed: Set<String>
    init {
        require(workspaceProtocol == WorkspaceAssistantProtocol.PROTOCOL) { "工作区协议不兼容，请更新配对两端" }
        spec = ToolSpec.fromDeclaration(declaration)
        require(spec.name in WorkspaceAssistantProtocol.fields) { "电脑返回了旧版或未知工作区工具" }
        val schema = spec.toResponsesJson().getJSONObject("parameters")
        require(schema.opt("type") == "object") { "工作区工具参数格式无效" }
        val fields = schema.getJSONObject("properties")
        argumentsAllowed = WorkspaceAssistantProtocol.fields.getValue(spec.name)
        require(fields.keys().asSequence().toSet() == argumentsAllowed) { "工作区工具不能接收原文、来源身份或旧工单字段" }
        require(WorkspaceAssistantProtocol.requiredFields(schema.getJSONArray("required")) == WorkspaceAssistantProtocol.required.getValue(spec.name)) {
            "工作区工具必须明确选择项目"
        }
        val project = fields.getJSONObject("project")
        require(project.opt("type") == "string")
        val choices = project.getJSONArray("enum")
        val values = (0 until choices.length()).map { index -> (choices.opt(index) as? String)?.takeIf(String::isNotBlank) ?: error("项目目录格式无效") }
        require(values.isNotEmpty() && values.distinct().size == values.size) { "项目目录为空或重复" }
        projects = values.toSet()
        if (spec.name == WorkspaceAssistantProtocol.SEND_REQUEST) validateAttachmentDeclaration(fields.getJSONObject("attachments"))
        if (spec.name == WorkspaceAssistantProtocol.SEND_REQUEST) require(fields.getJSONObject("brief").opt("type") == "string") { "工作区需求正文必须是文本" }
        if (spec.name == WorkspaceAssistantProtocol.READ_RESULT) require(fields.getJSONObject("query").opt("type") == "string")
        if (spec.name == WorkspaceAssistantProtocol.ASK_WORKSPACE) require(fields.getJSONObject("question").opt("type") == "string")
        if ("reference" in argumentsAllowed) {
            val reference = fields.getJSONObject("reference")
            val properties = reference.getJSONObject("properties")
            val requiredFields = reference.getJSONArray("required")
            require(reference.opt("type") == "object" && properties.keys().asSequence().toSet() == WorkspaceAssistantProtocol.referenceFields &&
                properties.keys().asSequence().all { properties.getJSONObject(it).opt("type") == "string" } &&
                WorkspaceAssistantProtocol.requiredFields(requiredFields) == WorkspaceAssistantProtocol.referenceFields) {
                "工作区结果引用参数格式无效"
            }
        }
    }
    override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
    override fun checkAccess() = verifyScope()
    override fun executeWithOutcome(argumentsJson: String): ToolExecution {
        val parser = JSONTokener(argumentsJson)
        val arguments = parser.nextValue()
        require(arguments is JSONObject && parser.nextClean() == '\u0000') { "工作区工具参数应为一个对象" }
        require(arguments.keys().asSequence().all { it in argumentsAllowed }) { "工作区工具含未知参数" }
        require(arguments.opt("project") is String && arguments.getString("project") in projects) { "请选择当前目录中的工作区" }
        if (spec.name == WorkspaceAssistantProtocol.SEND_REQUEST)
            require((arguments.opt("brief") as? String)?.isNotBlank() == true) { "brief 必填：写下要做成什么，工作区看不到这段对话" }
        if (arguments.has("attachments")) validateAttachments(arguments.opt("attachments"))
        if (arguments.has("query")) require((arguments.opt("query") as? String)?.isNotBlank() == true) { "查询条件应为文本" }
        if (spec.name == WorkspaceAssistantProtocol.ASK_WORKSPACE)
            require((arguments.opt("question") as? String)?.isNotBlank() == true) { "问题应为文本" }
        if (arguments.has("reference")) {
            require(!arguments.has("query")) { "请使用查询或结果引用" }
            WorkspaceResultRef.fromJson(arguments.getJSONObject("reference"))
        }
        checkAccess()
        return invokeOnDesktop(arguments)
    }
    override fun describe(argumentsJson: String) = when (spec.name) {
        WorkspaceAssistantProtocol.SEND_REQUEST -> "把需求交给工作区"
        WorkspaceAssistantProtocol.ASK_WORKSPACE -> "向工作区提问"
        else -> "查看工作区结果"
    }

    private fun validateAttachmentDeclaration(property: JSONObject) {
        require(property.opt("type") == "array") { "工作区附件声明必须是数组" }
        val items = property.getJSONObject("items")
        require(items.opt("type") == "object" &&
            items.getJSONObject("properties").keys().asSequence().toSet() == WorkspaceAssistantProtocol.attachmentFields &&
            WorkspaceAssistantProtocol.requiredFields(items.getJSONArray("required")) == WorkspaceAssistantProtocol.attachmentRequired) {
            "工作区附件声明格式无效"
        }
    }

    private fun validateAttachments(raw: Any?) {
        val array = raw as? org.json.JSONArray ?: error("attachments 必须是数组")
        require(array.length() > 0) { "attachments 不能是空数组" }
        val seen = mutableSetOf<String>()
        for (index in 0 until array.length()) {
            val item = array.opt(index) as? JSONObject ?: error("附件 ${index + 1} 必须是对象")
            val shape = item.keys().asSequence().toSet()
            val byText = shape == setOf("name", "text")
            val byRef = shape == setOf("name", "ref")
            require(byText || byRef) { "附件 ${index + 1}：写 name 和 text，或 name 和 ref，二选一" }
            val name = item.opt("name") as? String ?: error("附件 ${index + 1} 的 name 必须是文本")
            require(name.isNotEmpty() && name.length <= 120 && name != "." && name != ".." &&
                name.none { it == '/' || it == '\\' || it.isISOControl() }) { "附件 ${index + 1} 的 name 无效" }
            require(seen.add(name)) { "附件 ${index + 1} 的 name 重复" }
            if (byText) {
                val text = item.opt("text") as? String ?: error("附件 ${index + 1} 的 text 必须是文本")
                require(text.isNotBlank()) { "附件 ${index + 1} 的 text 不能为空" }
            } else {
                val raw = item.opt("ref")
                if (raw is JSONObject) WorkspaceResultRef.fromJson(raw)
                else {
                    val ref = (raw as? String)?.trim().orEmpty()
                    require(ref.isNotEmpty() && ref.length <= 256 && ref.none(Char::isISOControl)) { "附件 ${index + 1} 的 ref 无效" }
                }
            }
        }
    }
}
