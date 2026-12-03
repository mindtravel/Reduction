package com.mindtravel.reduction.plugin.harness.legacy.node.engine

import com.mindtravel.reduction.runtime.loading.tool.ScopedAssistantTool
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkflowRole
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceHandoff
import com.mindtravel.reduction.runtime.api.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** The only capability available to the user-facing model. A receipt is scoped to its workspace. */
class DelegateTaskTool private constructor(
    private val projects: List<String>, private val turnId: String, private val userText: String,
    private val submit: (JSONObject) -> JSONObject, private val receipt: (String,String) -> JSONObject,
    private val report: ((String,JSONObject)->JSONObject)?, private val unread:Int, private val control:((String,String,String)->Unit)?, private val askUser:((String,String,String)->Unit)?,
    private val origin: ChiefDispatchOrigin?,
    private val selectedCardId: (String) -> String,
    private val stillAuthorized: () -> Boolean
) : ScopedAssistantTool {
    private val researchProjects = projects.filter(WorkflowPolicy::personalProject)
    private val researchAvailable = researchProjects.isNotEmpty() && WorkflowPolicy.allows(WorkflowRole.PERSONAL,"alphaxiv_discover")
    private val organizeAvailable = researchProjects.isNotEmpty() && WorkflowPolicy.allows(WorkflowRole.PERSONAL,"organize_cards") && WorkflowPolicy.allows(WorkflowRole.PERSONAL,"read_selected_materials")
    private val skills = listOfNotNull("alphaxiv_discover".takeIf { researchAvailable },"organize_cards".takeIf { organizeAvailable })
    private val materialAccess = researchProjects.isNotEmpty() && WorkflowPolicy.allows(WorkflowRole.PERSONAL,"read_selected_materials")
    private val cardDelivery = researchProjects.isNotEmpty() && WorkflowPolicy.allows(WorkflowRole.PERSONAL,"card") && report != null
    private val reportTransfer = materialAccess && cardDelivery
    private val projectDescription = "目标工作区；仅一个可省略。各工作区卡片权限如下：card 是允许的动作，空数组表示无卡片权限；" +
        "cardNames 为 null 时不限卡名，为数组时只允许完整卡名精确匹配，不是目录前缀；" +
        "usePersonalCards=true、library=personal 表示个人原卡库，否则 library=workspace 表示工作区卡库。" +
        "交付目标卡须具备 read、deliver，创建或修改还须 edit；目标卡名必须在接收工作区授权内。\n" +
        JSONObject().apply { projects.forEach { put(it, WorkflowPolicy.cardGrant(it).cardPermissions()) } }
    override val spec = ToolSpec(NAME,
        "向工作区 Chief 委派一个交付目标，由 Chief 自主派遣 Staff。收到结果通知后再处理交付。查询已有任务时只传工单号和工作区。"+
            "本条用户消息的文件原件由宿主自动随单保存，Agent 可在只读 /input/attachments 中用 Bash 按需读取，不必把附件名填入项目 files。"+
            (if(unread>0)"工作区有 $unread 份未收汇报，需要跟进时用 reportPage 读取。" else ""),
        listOf(
            ToolParam("project",projectDescription,required=projects.size>1,choices=projects),
            ToolParam("goal","本次要交付的结果",required=false),
            ToolParam("orderTitle","接续已有工单时填写该工单的完整摘要",required=false),
            ToolParam("intentQuote","用户本轮与该工作区有关的原话，可节选",required=false),
            ToolParam("acceptance","能判断交付是否完成的具体条件",required=false),
            ToolParam("constraints","用户明确提出的限制及约定",required=false),
            ToolParam("files","用户本轮明确指定的项目相对文件名",required=false,jsonType=JsonType.Array,items=JsonType.Text),
            ToolParam("parentTicket","接续的同一工作区执行编号",required=false),
            ToolParam("ticket","要查看的已有工单号",required=false)
        ) + (if(askUser!=null)listOf(ToolParam("question","需要用户确认时填写具体问题，保留到任务列表并等待回答，本次不派单",required=false)) else emptyList()) + (if(control!=null)listOf(ToolParam("action","resume 只恢复暂停的执行；cancel 停止已有执行。只传 action、project、ticket，可带 summary。补充新目标用 orderTitle 和 goal，先查同一工单的最新交付。",required=false,choices=listOf("resume","cancel"))) else emptyList()) + (if(report!=null)listOf(
            ToolParam("reportPage","读取 Chief 汇报。页码从零起；不带 ticket 查工作区目录，带 ticket 查完整正文",required=false,jsonType=JsonType.Integer),
            ToolParam("revision","继续分页或确认收件时携带上次返回的版本",required=false),
            ToolParam("received","完整读完后用 ticket、revision 和 true 确认收件",required=false,jsonType=JsonType.Boolean)
        ) else emptyList()) + (if(reportTransfer)listOf(
            ToolParam("sourceReports","交给具备目标卡交付权限的个人工作区制作卡片的已交付汇报。按 project 的卡名、动作和卡库权限选择接收工作区；来源必须是另一工作区，从其汇报目录选择版本。",false,
                jsonType=JsonType.Array,items=JsonType.Object,fields=listOf(
                    ToolParam("project","来源工作区"),ToolParam("ticket","来源执行"),ToolParam("revision","来源汇报版本")))
        ) else emptyList()) + (if(cardDelivery)listOf(
            ToolParam("deliveryCard","助手读取工作区交付的卡片，传回执中的卡片 id、ticket、SHA-256 作为 revision，和 cardPage",false),
            ToolParam("cardPage","已交付 CARD 正文页码，从零开始，按 nextPage 继续",false,jsonType=JsonType.Integer)
        ) else emptyList()) + (if(materialAccess)listOf(
            ToolParam("cards","本轮用户点名交给个人工作区的卡片名",required=false,jsonType=JsonType.Array,items=JsonType.Text),
            ToolParam("currentLog","用户要求引用本轮日志时使用",required=false,jsonType=JsonType.Boolean)
        ) else emptyList()) + if (skills.isNotEmpty()) listOf(
            ToolParam("skill","个人工作区技能。论文检索须引用本轮研究问题原文，卡片整理须随附用户选定的卡片名。只需原文 PDF 时把 arXiv 编号作为 goal。",required=false,choices=skills)
        ) else emptyList())
    private data class Submission(val id: String, val awaitingNotification: Boolean)
    private val sent = mutableMapOf<UUID, Submission>()

    private fun canonicalRequest(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { key ->
            JSONObject.quote(key) + ":" + canonicalRequest(value.get(key))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonicalRequest(value.get(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }
    override fun execute(argumentsJson: String): String = executeWithOutcome(argumentsJson).text

    override fun checkAccess() {
        check(stillAuthorized()) { "工作区绑定或委派权限已变化，请重新发送这条消息" }
    }

    override fun executeWithOutcome(argumentsJson: String): ToolExecution {
        checkAccess()
        val args=JSONObject(argumentsJson)
        val project=args.optString("project").ifBlank { projects.singleOrNull().orEmpty() }
        require(project in projects) { "请指定已绑定的工作区" }
        if(args.has("cardPage") || args.has("deliveryCard")) {
            require(cardDelivery && project in researchProjects && args.keys().asSequence().all { it in setOf("project","ticket","revision","deliveryCard","cardPage","summary") })
            return ToolExecution(requireNotNull(report)(project,args).toString())
        }
        if (args.has("sourceReports")) require(reportTransfer && project in researchProjects && args.optString("goal").isNotBlank() &&
            listOf("action","ticket","reportPage","received","skill","question").none(args::has)) { "请选择个人工作区并指定制卡目标" }
        if(args.has("question")){
            require(args.keys().asSequence().all { it in setOf("project","question","summary") }) { "提问只传 project 和 question" }
            val question=args.getString("question").trim()
            require(question.length in 1..500) { "请用一句简短的话提问（最多 500 字）" }
            requireNotNull(askUser)(project,turnId,question)
            return ToolExecution(JSONObject().put("waitingForUser",true).toString())
        }
        val ticket=args.optString("ticket").trim()
        if(args.has("action")){
            val action=args.getString("action")
            require(action in setOf("resume","cancel")) { "action 只能是 resume 或 cancel" }
            require(!args.has("reportPage") && !args.has("received")) { "读取汇报与控制执行请分开调用" }
            val id=runCatching { UUID.fromString(ticket).toString() }.getOrNull()
                ?: error("请提供已有执行的完整 ticket；可先查工作区汇报")
            val state=receipt(project,id)
            val status=state.getString("status")
            val extras=args.keys().asSequence().filterNot { it in setOf("project","ticket","action","summary") }.toList()
            if(action=="resume" && status!="paused"){
                val guidance=when(status){
                    "done" -> "这次执行已交付。先读 result；有新线索时先查原工单后续交付，仍缺内容再用 orderTitle 和 goal 接续。"
                    "queued","running" -> "这次执行已在队列或正在运行，请跟进现有执行。"
                    else -> "这次执行目前无法恢复，可先查工作区汇报。"
                }
                return ToolExecution(state.put("controlApplied",false).put("guidance",guidance).toString())
            }
            require(extras.isEmpty()) { "控制执行只传 project、ticket、action，可带 summary。补充目标或资料请用 orderTitle 和 goal 单独交办。" }
            requireNotNull(control) { "当前连接不能控制执行" }(project,id,action)
            return ToolExecution(receipt(project,id).toString())
        }
        if(args.has("reportPage") || args.has("received")){
            require(!args.has("goal") && !args.has("files") && !args.has("skill") && !args.has("orderTitle") && !args.has("cards") && !args.has("currentLog")) { "读汇报与新交办需分开" }
            return ToolExecution(requireNotNull(report) { "当前连接无法读取主管汇报" }(project,args).toString())
        }
        val goal=args.optString("goal").trim()
        require(ticket.isEmpty() != goal.isEmpty()) { "请提供交付目标或已有工单号" }
        if(ticket.isNotEmpty()) return ToolExecution(receipt(project,UUID.fromString(ticket).toString()).toString())
        require(goal.length <= 8000)
        val files=args.optJSONArray("files") ?: JSONArray()
        require(files.length()<=4)
        for(i in 0 until files.length()) {
            val path=files.getString(i)
            require(path.isNotBlank() && userText.replace('\\','/').contains(path.replace('\\','/'))) { "附档需要用户在本轮指定文件名" }
        }
        val skill=args.optString("skill")
        if(skill.isNotEmpty())require(skill in skills && project in researchProjects && files.length()==0) { "该工作区无法执行所选技能" }
        if(skill=="alphaxiv_discover")require(userText.contains(goal)) { "检索问题须来自本轮用户消息" }
        if(skill=="organize_cards")require((args.optJSONArray("cards")?.length() ?: 0)>0) { "请明确选择要整理的卡片" }
        val selected=JSONArray()
        if(args.has("cards")){
            val cards=args.getJSONArray("cards")
            for(i in 0 until cards.length()){
                val name=cards.getString(i)
                require(name.isNotBlank() && userText.contains(name)) { "引用卡片需由用户在本轮点名" }
                selected.put(JSONObject().put("kind","card").put("key",selectedCardId(name)))
            }
        }
        if(args.has("currentLog")) {
            val include=args.get("currentLog") as? Boolean ?: error("日志选项需要布尔值")
            if(include){
                require(userText.contains("日志") || userText.contains("log",true)) { "请先指定需要引用本轮日志" }
                selected.put(JSONObject().put("kind","session").put("key",turnId))
            }
        }
        if(selected.length()>0)require(materialAccess && project in researchProjects && skill!="alphaxiv_discover" && selected.length()<=16) { "所选资料只能用于个人工作区内部任务" }
        val handoff=WorkspaceHandoff.from(args,userText).toJson()
            .put("project", project).put("goal", goal).put("files", files).apply {
                args.optString("orderTitle").trim().takeIf(String::isNotEmpty)?.let { put("orderTitle", it) }
                if (args.has("parentTicket")) put("parentTicket", UUID.fromString(args.getString("parentTicket")).toString())
                if (selected.length() > 0) put("materials", selected)
                if (args.has("sourceReports")) put("sourceReports", args.getJSONArray("sourceReports"))
                if (skill.isNotEmpty()) put("skill", skill)
                origin?.let { put("originMessageId", it.messageId).put("originAt", it.at) }
            }
        // A synced user message has one identity even when continued through the other device.
        val identity = JSONArray(listOf(NAME, origin?.messageId ?: turnId, canonicalRequest(handoff))).apply {
            if (origin?.attachments?.isNotEmpty() == true) put(origin.attachmentsJson())
        }.toString()
        val request = UUID.nameUUIDFromBytes(identity.toByteArray(Charsets.UTF_8))
        val submission=sent.getOrPut(request) {
            val accepted = submit(handoff.put("request", request.toString()))
            val rawId = accepted.getString("id")
            val id = UUID.fromString(rawId).toString()
            require(id.equals(rawId, ignoreCase = true)) { "工单回执缺少完整编号" }
            Submission(id, origin != null && accepted.opt("awaitingNotification") == true && accepted.optString("project") == project)
        }
        if (submission.awaitingNotification) {
            val result = JSONObject().put("ticket",submission.id).put("project",project).put("awaitingNotification",true)
            return ToolExecution(result.toString(), awaitingNotification = true, notificationProject = project)
        }
        return ToolExecution(receipt(project,submission.id).toString())
    }

    companion object {
        const val NAME="delegate_task"
        fun create(settings: WorkspaceDirectoryGrants, turnId:String, userText:String, submit:(JSONObject)->JSONObject,
                   receipt:(String,String)->JSONObject, report:((String,JSONObject)->JSONObject)?=null,
                   pending:((String)->Int)?=null, control:((String,String,String)->Unit)?=null, askUser:((String,String,String)->Unit)?=null,
                   origin: ChiefDispatchOrigin? = null, stillAuthorized: () -> Boolean = { true },
                   selectedCardId: (String) -> String): DelegateTaskTool? {
            if(!WorkflowPolicy.allows(WorkflowRole.ASSISTANT,NAME)) return null
            val projects=settings.agentDirectories.map { it.projectId }.filter(String::isNotBlank).distinct().sorted()
            return if(projects.isEmpty()) null else DelegateTaskTool(projects,turnId,userText,submit,receipt,report,if(pending==null)0 else projects.sumOf(pending),control,askUser,origin,selectedCardId,stillAuthorized)
        }
    }
}
