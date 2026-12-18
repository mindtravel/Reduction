package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools
import com.mindtravel.reduction.runtime.loading.tool.deliverySnapshot

import com.mindtravel.reduction.runtime.loading.tool.CardSnapshot

import com.mindtravel.reduction.runtime.api.card.CardWriteTarget

import com.mindtravel.reduction.runtime.api.card.CardEffect

import com.mindtravel.reduction.runtime.api.card.CARD_VERSION_CHANGED
import com.mindtravel.reduction.runtime.api.card.CARD_VERSION_REQUIRED
import com.mindtravel.reduction.runtime.api.card.CardAction
import com.mindtravel.reduction.runtime.api.card.CardNames
import com.mindtravel.reduction.runtime.loading.tool.PdfSource


import com.mindtravel.reduction.plugin.standard.cards.format.CardComponents.revision
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.plugin.standard.cards.format.cardTextStyles

import com.mindtravel.reduction.data.storage.library.lifecycleRevision
import com.mindtravel.reduction.plugin.standard.cards.path
import com.mindtravel.reduction.runtime.api.model.JsonType

import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.CardChangeSource
import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.plugin.standard.cards.format.CardTableProblem
import com.mindtravel.reduction.plugin.standard.cards.format.CardComponents
import com.mindtravel.reduction.plugin.standard.cards.format.CardDeliveryEvidence
import org.jsoup.Jsoup
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.card.cardOperation
import com.mindtravel.reduction.runtime.api.card.CardAction.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class CardTool(val cards: CardRepository, private val files: CardFileAccess, private val settings: WorkspaceDirectoryGrants, private val sources: CardSources? = null, val prompts: PromptCatalog, private val libraryRoot:File?=null,
    /** The workspace's live file policy: it decides which paths attach/import may read. Null keeps the library root only. */
    private val fileScope: ((File) -> File)? = null) : ChatTool {

    override val metadata = CapabilityMetadata(provider = CapabilityProvider.CARD,
        resources = setOf(CapabilityResource.PATHS), keepsWholeResult = true)

    private val libraryEditing=libraryRoot!=null
    private val storage = files.tool(settings)
    private val blocks = CardBlocksTool(cards)
    private var images = emptyList<ChatImage>()
    override fun pictures() = images.also { images = emptyList() }
    override val spec: ToolSpec get() = if (libraryEditing) workspaceDeclaration(prompts) else baseSpec

    companion object {
        fun workspaceDeclaration(prompts: PromptCatalog): ToolSpec = baseSpec.copy(
            description = listOf(baseSpec.description, prompts.resource("workflow/personal-card").body)
                .filter(String::isNotBlank).joinToString("\n")
        )

        /** Every value `do.action` may take; each role is then shown the subset it may use. */
        private val declaredActions = CardAction.declaredActions()

        private val baseSpec = ToolSpec("card", "读卡片正文和版本用 {\"card\":\"卡名\"}；读完整 CARD 源码和版本用 {\"card\":\"卡名\",\"do\":{\"source\":true}}。按组件编辑，查看同版本渲染图。" +
            "要撤销助手对这张卡最近一次改动、把卡改回去时，用 {\"do\":{\"undo\":true}} 恢复改动前正文，不要重新编辑正文代替。" +
            CardReadTools.CARD_WRITING + "做卡内可播放、可编辑的演示卡（slides）时，用 {\"do\":{\"help\":true}} 看演示格式和挂载方法。", listOf(
            ToolParam("deliverable", "交付到任务指定成果时填写目标编号。", false),
            ToolParam("card", "卡片 ID 或用于查找的全名；列目录时可省略", required=false),
            ToolParam("do", "每次提交一种操作，字段都放入 do。只读完整正文和版本用最短写法 {\"card\":\"卡名\"}，省略 do；读源码和版本用 {\"card\":\"卡名\",\"do\":{\"source\":true}}。用 {\"do\":{\"blocks\":true}} 读取组件的 ref 和 tag。用 {\"do\":{\"help\":true}} 查看当前工具用法。", false, jsonType = JsonType.Object, fields=listOf(
                ToolParam("comment","写入新的批注正文；可用 quote 选中唯一段落，或用 pdf 与 page 标注附件原页",false),
                ToolParam("quote","新增引用时传原文，并在 source 中提供完整 HTTPS 链接。配合 comment 时用它定位原文或记录 PDF 页摘录。",false),
                ToolParam("pdf","本卡有多个 PDF 时，用附件名或编号指定要批注的版本",false),
                ToolParam("page","操作指定的页码，从 1 开始。",false,jsonType=JsonType.Integer),
                ToolParam("note","要标为私人标注的现有单行原文。转换 {note:原文} 时只传括号内的原文，不带 note:。",false),
                ToolParam("date","将唯一、尚未标注的单行原文标为日期",false),
                ToolParam("private","与当前 ref 一起设置完整组件隐私；true 包裹，false 仅解除所选私密容器",false,jsonType=JsonType.Boolean),
                ToolParam("components","新建私密组的子组件数组。每项有 type；media 使用本卡附件 id；private 可继续含 components。",false,jsonType=JsonType.Array,items=JsonType.Object),
                ToolParam("ref","先用 blocks 取得当前组件引用。与 text、note、view 合用时定位编辑对象。block.move 用 ref 指定要移动的组件。",false),
                ToolParam("move","移动已有独立组件：先用 {blocks:true} 取当前 ref，再用 {move:源ref,at:{after:目标ref}} 或 before。新增图片才用 media。",false),
                ToolParam("at","先用 blocks 读取当前 ref。before 和 after 只选一个。新增组件可省略 at 并追加到末尾。",false,jsonType = JsonType.Object,fields=listOf(
                    ToolParam("before","插在此组件前",false), ToolParam("after","插在此组件后",false)
                )),
                ToolParam("blocks","修改表格时第一步传 true：返回表格专用 revision、tableRef、列名、每格 cellRef 和完整原文 text。",false,jsonType = JsonType.Boolean),
                ToolParam("render","true 查看渲染图。可用 revision 核对正文版本，用 view 选择画面，用 page 翻页。",false,jsonType = JsonType.Boolean),
                ToolParam("view","用于选择操作的显示方式。render 默认 public，author 含私人标注。",false)
            ) + listOf(
                ToolParam("export","导出卡片。导出 PNG 时可用 page 选择一个分片。",false,CardExportRoutes.formats(CardExportRoutes.Host.WINDOWS)),
                ToolParam("source","放在 do 内：{\"card\":\"卡名\",\"do\":{\"source\":true}} 读取完整 CARD 正文及版本。与 quote 同传时是 HTTPS 来源链接。" +
                    "与 import 或 importMarkdown 同传时是挂载目录名。",false,
                    jsonType=JsonType.Boolean,otherTypes=listOf(JsonType.Text)),
                ToolParam("deliver","true 将指定现有卡片的链接与当前版本交付给 Assistant。成功写入的卡片自动列入交付。",false,jsonType=JsonType.Boolean),
                ToolParam("help","true 查看完整组件编辑方法",false,jsonType=JsonType.Boolean),
                ToolParam("attachments","true 列出这张卡的附件",false,jsonType=JsonType.Boolean),
                ToolParam("read","读取指定附件",false),ToolParam("attach","挂载工作区内的文件",false),
                ToolParam("id","要删除的附件 ID；也可传 attachments 返回的唯一条目原文。",false),
                ToolParam("import","从已授权的挂载目录复制文件为附件。可用 source 选择挂载目录名。",false),
                ToolParam("importMarkdown","从已授权的挂载目录读取 Markdown 文件并导入正文。可用 source 选择挂载目录名。",false),
                ToolParam("list","true 列出卡片名，folder 可限定目录",false,jsonType=JsonType.Boolean),
                ToolParam("folder","逻辑目录",false),
                ToolParam("create","新卡的完整 HTML 或 Markdown 正文",false),
                ToolParam("rename","把卡片改名为新名字（不含文件夹；换文件夹用 moveFolder）。需要读卡得到的 revision。",false),
                ToolParam("moveFolder","把卡片移到目标文件夹（空字符串表示卡库根目录），卡名不变。需要读卡得到的 revision。",false),
                ToolParam("replace","替换整卡的 HTML 或 Markdown 正文，需要 source 返回的当前 revision。",false),
                ToolParam("undo","撤销助手最近一次对这张卡的改动，恢复到改动前的正文；用户要改回去、恢复原样或撤回刚改的内容时用它，不要重新编辑正文。卡片在这之后又被别处改过时不覆盖，会说明无法撤销。",false,jsonType=JsonType.Boolean),
                ToolParam("githubActivity","公开仓库 owner/repo。须启用 github_repository；将全部 Issue 和 PR 写入命名卡或按 ID 刷新同一卡的自动区，保留手写内容。",false),
                ToolParam("action","表格先读 blocks。选区用 table.range.describe；table.merge / table.unmerge 使用 selection.start 与 end。单格用 table.cell.replace，批量用 table.cells.replace，提交未知用 table.reconcile 查询。块移动用 block.move；删除整卡用 card.delete 并传读卡得到的 revision，恢复用 card.restore 和 trashId；删除附件用 attachment.delete，并传 attachments 中唯一条目的原文或 ID 和读卡得到的 revision。",false,
                    choices=declaredActions),
                ToolParam("tableRef","从 blocks 的表格条目原样复制。",false),
                ToolParam("selection","表体矩形的 start/end，均使用 cellRef 或均使用从 1 开始的 row、column。",false,jsonType=JsonType.Object),
                ToolParam("cellRef","从该表 rows 的单元格复制，代替 row 和 column。",false),
                ToolParam("changes","同一表格的原子批量替换。每项含 cellRef 或 row+column，以及 old 和 text。",false,jsonType=JsonType.Array,items=JsonType.Object),
                ToolParam("operationId","写入回执或 reconcile_write 返回的操作编号；table.reconcile 只读取本卡的提交记录。",false),
                ToolParam("from","card.delete 可选的源卡当前规范全名",false),
                ToolParam("to","card.restore 可选的恢复目标完整卡名（含目录）；省略表示恢复原路径",false),
                ToolParam("trashId","恢复需要删除动作返回的这一份删除凭据",false),
                ToolParam("revision","读取卡片或组件目录后改正文时，复制同次 blocks 或 source 返回的 revision 一起提交；用 ref 或 at 定位组件时引用本身也绑定版本。改名、换文件夹、删除整卡和删除附件使用读卡得到的 revision。版本过期会拒绝并提示重新读取，不要用旧内容覆盖。",false),
                ToolParam("text","组件文字和替换文字均按纯文本保存，包括 Markdown 井号。",false),
                ToolParam("style","新增 text 组件的样式。二级标题用 {\"text\":\"小标题\",\"style\":\"h2\"}，三级标题用 h3。写入后用 blocks 核对 tag。routine 用于合写 API 开销、开源说明和仓库链接。ref 或 target 只改原组件内容，改变已有组件类型需读取 source 和 revision 后用 replace。",false,choices=cardTextStyles),
                ToolParam("target","唯一匹配的原文片段或组件标签。与 text 同传修改文字，与 view 同传切换表格样式 table、share 或 bar。",false),
                ToolParam("old","表格操作要求完整、精确的单元格当前 text，可为空字符串。其他组件的 ref + old 可替换唯一原文片段。",false),
                ToolParam("media","本卡已有附件编号或文件名，也可传工作区或任务只读材料目录内的绝对路径并导入为附件。新增图片要传读卡得到的 revision。",false),
                ToolParam("caption","媒体图注或表格标题",false),
                ToolParam("svg","自包含的静态 SVG 源码",false),
                ToolParam("timeline","时间轴事件数组。每项为 [时间文字, 事件文字]，按传入顺序展示。",false,
                    jsonType=JsonType.Array,items=JsonType.Array),
                ToolParam("rows","表格数据的二维数组。各行列数一致，单元格为文字或数字。可用 view 选择 table、share 或 bar。",false,
                    jsonType=JsonType.Array,items=JsonType.Array),
                ToolParam("columns","表头数组。元素为文字或数字，个数与 rows 的列数一致。",false,
                    jsonType=JsonType.Array,items=JsonType.Text,otherItemTypes=listOf(JsonType.Number)),
                ToolParam("row","table.cell.replace 使用从 1 开始的表体行号。旧协议支持行标签。",false,otherTypes=listOf(JsonType.Integer)),
                ToolParam("table","用表格标题定位要修改的行",false),
                ToolParam("column","唯一表头名称或从 1 开始的列号。",false,otherTypes=listOf(JsonType.Integer)),
                ToolParam("url","要插入的 HTTPS 链接或本机绝对路径。与 text 同传以指定显示文字。",false)
            ))
        ).map { if (it.name=="do") CardTableProtocol.project(it,declaredActions) else it })
    }

    init {
        if (libraryEditing) {
            val available = CardAction.entries
            val expected = available.flatMap { it.modelArguments() }.toSet() + MOVE.field
            val actual = baseSpec.parameters.single { it.name == "do" }.fields.map { it.name }.toSet()
            check(expected == actual) { "CARD 声明与操作字段不一致。缺失 ${expected - actual}，多余 ${actual - expected}" }
        }
    }

    fun help(op: JSONObject, declaration: ToolSpec = spec): String {
        HELP.requireArguments(op)
        val schema = declaration.parameters.single { it.name == "do" }
        return buildString {
            appendLine(schema.description)
            if (schema.fields.any { it.name=="changes" }) {
                appendLine("""表格：先读 {"do":{"blocks":true}}，复制 tableRef、revision、cellRef 和完整 text。例 {"do":{"action":"table.cell.replace","tableRef":"…","row":2,"column":"负责人","old":"李","text":"王","revision":"…"}}。批量使用 table.cells.replace + changes。合并例 {"do":{"action":"table.merge","revision":"…","tableRef":"…","selection":{"start":{"row":1,"column":1},"end":{"row":2,"column":2}}}}；多个非空格需显式 text。覆盖坐标不能单独改字。卡片在你读过之后被改了会拒绝，重新读取后再改，不要用旧内容覆盖。""")
            }
            for (field in schema.fields) {
                append("- ").append(field.name).append(' ').append(field.description)
                if (field.choices.isNotEmpty()) append(" 可选值 ").append(field.choices.joinToString("、")).append('。')
                appendLine()
            }
            if (schema.fields.any { it.name == "create" } && CardDeliveryEvidence.SLIDES.guide.isNotBlank()) {
                appendLine()
                append("卡内演示卡（slides）：").append(CardDeliveryEvidence.SLIDES.guide)
            }
        }.trimEnd()
    }

    fun pdfAttachment(name:String, selector:String?): PdfSource {
        require(libraryEditing && cards.document(name) != null) { "卡片不存在" }
        val list = JSONArray(storage.execute(JSONObject().put("action","list").put("card",name).toString()))
        val pdfs = (0 until list.length()).map(list::getJSONObject).filter { it.getString("type") == "application/pdf" || it.getString("name").endsWith(".pdf",true) }
        val matching = pdfs.filter { selector == null || selector == it.getString("name") || selector.removePrefix("media:") == it.getString("id") }
        require(matching.size == 1) { "请选择本卡的一份 PDF：" + pdfs.joinToString { it.getString("name") + " (" + it.getString("id") + ")" } }
        val meta = matching.single()
        val id = meta.getString("id")
        val file = if (id.matches(Regex("[0-9a-f]{32}"))) cards.listAttachments(name).singleOrNull { it.id.value == id }?.let(cards::originalCopy) else cards.mediaFile(id)
        require(file != null && file.isFile) { "附件原件缺失" }
        val sha = meta.getString("sha256")
        if (id.matches(Regex("[0-9a-f]{32}"))) {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            java.security.DigestInputStream(file.inputStream(),digest).use { it.transferTo(java.io.OutputStream.nullOutputStream()) }
            check(digest.digest().joinToString("") { "%02x".format(it) } == sha) { "PDF 附件内容已变化" }
        }
        return PdfSource(file,meta.getString("name"),"media:" + id,sha)
    }

    override fun execute(argumentsJson: String): String = execute(argumentsJson,null)

    fun execute(argumentsJson: String, delivery: ((String,CardSnapshot?) -> Unit)?): String =
        execute(argumentsJson, null, delivery)

    fun execute(argumentsJson: String, commit: CardCommit?, delivery: ((String,CardSnapshot?) -> Unit)?): String {
        val parsed = runCatching {
            val args = JSONObject(argumentsJson)
            val raw = cardOperation(args) ?: JSONObject().put("source", true)
            CardAction.decode(if (raw.optString("action") == "block.move") JSONObject().put("move", raw.getString("ref")) else raw)
        }.getOrNull()
        val active = cards.activeChangeSource()
        val source = if (parsed == IMPORT || parsed == IMPORT_MARKDOWN) CardChangeSource.import()
            else active ?: CardChangeSource.assistant()
        // Without a task's origin this tool answers the user's own request in the conversation.
        val origin = cards.activeWriteOrigin() ?: CardRepository.WriteOrigin(userAsked = true)
        return cards.withChangeSource(source, origin) { executeAction(argumentsJson, commit, delivery) }
    }

    private fun executeAction(argumentsJson: String, commit: CardCommit?, delivery: ((String,CardSnapshot?) -> Unit)?): String {
        images = emptyList()
        val args = JSONObject(argumentsJson)
        val name = args.optString("card")
        val raw = cardOperation(args) ?: JSONObject().put("source", true)
        val op = if (raw.optString("action") == "block.move") {
            require(raw.has("ref") && raw.has("at")) { "block.move 需要 ref 和 at" }
            JSONObject().put("move",raw.getString("ref")).put("at",raw.getJSONObject("at"))
                .apply { if (raw.has("revision")) put("revision", raw.getString("revision")) }
        } else raw
        val action = CardAction.decode(op)
        require(action !in setOf(CARD_MOVE,CARD_DELETE,CARD_RESTORE,DELETE)) { "整卡移动、删除和恢复需要通过已授权的工作区执行" }
        action.requireArguments(op)
        if (action == DELIVER) {
            require(libraryEditing && delivery != null && op.getBoolean("deliver"))
            val row = requireNotNull(cards.resolve(name)) { "卡片不存在" }
            val card = cards.deliverySnapshot(row.id.value)
            commit?.check(row.id.value)
            delivery(row.id.value,card)
            return card.receipt.toString()
        }
        if (action == CREATE) {
            require(libraryEditing)
            val path = requireNotNull(CardRepository.cleanName(name))
            cards.agentEditable(path,creatingDraft=true)
            val document = com.mindtravel.reduction.plugin.standard.cards.format.CardDocument.from(op.getString("create"))
            val id = commit.edit(cards,path) { cards.create(path,document,id=commit?.creationId ?: com.mindtravel.reduction.runtime.api.materials.CardId.new()) }
            delivery?.invoke(id.value,cards.deliverySnapshot(id.value))
            return JSONObject().put("status","created").put("id",id.value).put("name",path).toString()
        }
        val row = if(name.isEmpty() || action == LIST) null else cards.resolve(name)
        val reference = row?.id?.value ?: name
        if (delivery == null || action.effect != CardEffect.EDIT) {
            val result = operate(reference,op,action,commit)
            if (commit == null) recordAssistantUndo(row, if (row == null) null else cards.resolve(row.id.value), action)
            return result
        }
        val result = operate(reference,op,action,commit)
        val after = cards.resolve(reference)
        commit?.check(after?.id?.value ?: reference)
        delivery(after?.id?.value ?: reference,after?.let { cards.deliverySnapshot(it.id.value) })
        if (commit == null) recordAssistantUndo(row, after, action)
        return result
    }

    private fun recordAssistantUndo(before: com.mindtravel.reduction.runtime.api.materials.Card?,
                                    after: com.mindtravel.reduction.runtime.api.materials.Card?, action: CardAction) {
        if (action.effect != CardEffect.EDIT || action == UNDO || before == null || after == null) return
        if (before.lifecycleRevision() == after.lifecycleRevision()) return
        cards.recordAssistantUndo(before, after)
    }

    private fun requireRevision(op:JSONObject, target:CardWriteTarget) {
        val revision = op.optString("revision")
        if (revision.isBlank()) throw ToolProblem("invalid_arguments", CARD_VERSION_REQUIRED)
        if (revision != target.revision) throw ToolProblem("version_conflict", CARD_VERSION_CHANGED)
    }

    private fun requireSaved(status:String) {
        when (status) {
            "saved" -> {}
            "version_conflict" -> throw ToolProblem("version_conflict", CARD_VERSION_CHANGED)
            else -> error("卡片保存失败：$status")
        }
    }

    private fun operate(name:String,op:JSONObject,action:CardAction,commit:CardCommit?):String {
        val request = JSONObject().put("card", name)
        if(action.effect == CardEffect.EDIT && action !in setOf(RENAME, MOVE_FOLDER))
            com.mindtravel.reduction.plugin.standard.cards.WorkflowPromptCards.requireAgentEditable(cards.pathOf(name),creatingDraft=op.has("create"))
        fun scopedFile(path:String):File {
            val source=File(path)
            if(libraryRoot==null)return source
            val base=libraryRoot.canonicalFile
            val resolved=(if(source.isAbsolute)source else File(base,path)).canonicalFile
            fileScope?.let { return it(resolved) }
            require(resolved.toPath().startsWith(base.toPath())) { "附件需要在当前工作区内" }
            return resolved
        }
        fun fileAction(action: String, field: String? = null, value: String? = null): String {
            val q = JSONObject().put("card",name).put("action",action)
            if (field != null) q.put(field,if(action=="import" && field=="path")scopedFile(requireNotNull(value)).path else value)
            return if (commit != null && action in setOf("export","import")) files.tool(settings,commit).execute(q.toString())
            else storage.execute(q.toString())
        }
        fun entries(): Map<String,JSONObject> {
            val list = JSONArray(fileAction("list"))
            val all = (0 until list.length()).map { list.getJSONObject(it) }
            val counts = all.groupingBy { it.getString("name") }.eachCount()
            val labels = all.map { it.getString("name") }.toMutableSet()
            return all.associateBy {
                val label = it.getString("name")
                if (counts[label] == 1) label else {
                    var candidate = "$label [" + it.getString("id") + "]"
                    while (!labels.add(candidate)) candidate += "#"
                    candidate
                }
            }
        }
        fun resolve(label: String) = entries()[label]
            ?: entries().values.singleOrNull { it.getString("id") == label }
            ?: error("未唯一匹配文件，请查看附件清单")
        fun update(change: JSONObject, revision: String? = if (op.has("revision")) op.optString("revision") else null): String {
            val applied = JSONObject(change.toString()).apply { remove("revision") }
            if (op.has("at")) applied.put("at",op.get("at"))
            val blockRequest = JSONObject().put("card",name).put("change",applied)
            if (revision != null) blockRequest.put("revision",revision)
            return blocks.execute(blockRequest.toString(),commit)
        }
        if(action == LIST){
            require(libraryEditing)
            require(op.getBoolean("list"))
            val folder=op.optString("folder").trimEnd('/')
            val personalCards = cards.list().filter { card ->
                !cards.isProgramCard(card.id) && (folder.isEmpty() || card.name.startsWith("$folder/"))
            }
            return JSONArray(personalCards.map { JSONObject().put("id",it.id).put("name",it.name) }).toString()
        }
        require(name.isNotBlank()) { "请指定卡片名" }
        if (action != LIST && cards.resolve(name) == null) cards.renamedPathOf(name)?.let { renamed ->
            throw ToolProblem("not_found", "卡片已改名为「$renamed」，请使用新名字或卡片 ID")
        }
        if (action == UNDO) return synchronized(cards) {
            require(op.optBoolean("undo")) { "undo 需要 true" }
            val row = cards.resolve(name) ?: throw ToolProblem("not_found","卡片不存在")
            require(!cards.isProgramCard(row.id.value) && !cards.isProgramCard(row.path)) { "程序卡只读" }
            val record = cards.assistantUndoRecord(row.id.value)
                ?: throw ToolProblem("not_found","这张卡没有可撤销的助手改动")
            if (record.optBoolean("undone")) throw ToolProblem("not_found","这张卡没有可撤销的助手改动")
            commit?.beforeWrite()
            commit?.check(row.id.value)
            val request = JSONObject().put("operationId", java.util.UUID.randomUUID().toString())
                .put("cardId", row.id.value).put("beforeRevision", record.optString("beforeRevision"))
            val receipt = JSONObject(cards.undoCard(request.toString()))
            commit?.check(row.id.value)
            when (receipt.optString("status")) {
                "saved" -> "已撤销，恢复为改动前的内容"
                "version_conflict" -> throw ToolProblem("version_conflict","卡片在你读过之后又被改过，没有覆盖它；重新读取后再改，不要用旧内容覆盖。")
                "not_found" -> throw ToolProblem("not_found","这张卡没有可撤销的助手改动")
                else -> throw ToolProblem("invalid_arguments","撤销未完成：" + receipt.optString("status"))
            }
        }
        if (action == REPLACE) return synchronized(cards) {
            require(libraryEditing && !cards.isProgramCard(name))
            val target = CardWriteTarget.read(cards,name)
            requireRevision(op,target)
            val document = com.mindtravel.reduction.plugin.standard.cards.format.CardDocument.from(op.getString("replace"))
            requireSaved(commit.save(cards,target,document))
            "已保存"
        }
        return when (action) {
            DELIVER, LIST, CREATE, REPLACE, UNDO, GITHUB_ACTIVITY, DELETE, CARD_MOVE, CARD_DELETE, CARD_RESTORE -> error("Operation already dispatched: $action")
            RENAME, MOVE_FOLDER -> synchronized(cards) {
                val current = cards.resolve(name) ?: run {
                    val renamed = cards.renamedPathOf(name)
                    throw ToolProblem("not_found", if (renamed != null) "卡片已改名为「$renamed」，请使用新名字或卡片 ID" else "卡片不存在")
                }
                val expected = op.optString("revision")
                require(expected.matches(Regex("[0-9a-f]{64}"))) { "改名和换文件夹需要读卡得到的 revision；请先读取卡片。" }
                val target = try { CardNames.renamedPath(current.path, action, op) }
                catch (error: IllegalArgumentException) { throw ToolProblem("invalid_arguments", error.message ?: "卡片名称或文件夹无效") }
                val result = commit.edit(cards, name) {
                    cards.rename(current.id.value, target, expected, com.mindtravel.reduction.plugin.standard.cards.WorkflowPromptCards.Writer.AGENT, null)
                }
                when (result.status) {
                    "renamed" -> JSONObject().put("status", "renamed").put("id", result.cardId)
                        .put("name", result.to).put("from", result.from).put("to", result.to)
                        .put("revision", result.revision).toString()
                    "path_conflict" -> {
                        val existing = result.existingPath ?: result.to ?: target
                        val id = result.existingCardId?.let { "（ID $it）" }.orEmpty()
                        throw ToolProblem("path_conflict", "重名：已有卡片「$existing」$id。请换一个名字，或先处理已有卡片。")
                    }
                    "not_found" -> throw ToolProblem("not_found",
                        result.renamedTo?.let { "卡片已改名为「$it」，请使用新名字或卡片 ID" } ?: "卡片不存在")
                    "forbidden" -> throw ToolProblem("permission", result.reason ?: "这张卡片不能改名")
                    "version_conflict" -> throw ToolProblem("version_conflict", "卡片版本已变化，请重新读取后再试。")
                    else -> throw ToolProblem("invalid_arguments", result.reason ?: "改名未完成：${result.status}")
                }
            }
            MOVE -> {
                require(op.optJSONObject("at") != null) { "移动需要 at:{after:ref} 或 at:{before:ref}" }
                update(op)
            }
            PRIVATE -> { require(op.has("ref")); update(op) }
            COMPONENTS -> {
                update(JSONObject().put("type","private").put("components",op.getJSONArray("components")))
            }
            HELP -> help(op)
            BLOCKS -> blocks.execute(request.toString())
            TABLE_CELL, TABLE_BATCH, TABLE_MERGE, TABLE_UNMERGE, TABLE_DESCRIBE, TABLE_RECONCILE -> tableOperation(name,op,action,commit)
            COMMENT -> synchronized(cards) {
                val target = CardWriteTarget.read(cards,name)
                requireRevision(op,target)
                val source = requireNotNull(target.content)
                val annotation = JSONObject(op.toString()).apply { remove("revision") }
                val edited = if (annotation.has("pdf") || annotation.has("page")) {
                    val pdf = pdfAttachment(name,annotation.optString("pdf").ifEmpty { null })
                    val page = annotation.opt("page")
                    require(page is Int && page > 0)
                    org.apache.pdfbox.Loader.loadPDF(pdf.file).use { require(page <= it.numberOfPages) { "页码超出原件范围" } }
                    com.mindtravel.reduction.plugin.standard.cards.format.CardAnnotation.pdfComment(source,pdf.reference,page,pdf.label,
                        annotation.getString("comment").trim(),annotation.optString("quote").trim())
                } else com.mindtravel.reduction.plugin.standard.cards.format.CardAnnotation.comment(source,annotation)
                if (edited != source) requireSaved(commit.save(cards,target,edited))
                "已保存批注"
            }
            NOTE, DATE -> if (action == NOTE && op.has("ref")) {
                update(op)
            } else synchronized(cards) {
                val target = CardWriteTarget.read(cards,name)
                requireRevision(op,target)
                val source = requireNotNull(target.content)
                val key = if (action == NOTE) "note" else "date"
                val edited = com.mindtravel.reduction.plugin.standard.cards.format.CardAnnotation.apply(source,JSONObject().put(key,op.getString(key)))
                requireSaved(commit.save(cards,target,edited))
                "已保存"
            }
            SHARE -> { require(op.getBoolean("share")); JSONArray("["+fileAction("export","format","pdf")+"]").getString(0) }
            SOURCE, RENDER -> {
                val row = cards.resolve(name)
                val source = row?.document ?: cards.document(name) ?: throw com.mindtravel.reduction.runtime.loading.tool.ToolProblem("not_found","卡片不存在")
                val contentRevision = revision(source)
                val version = row?.lifecycleRevision() ?: contentRevision
                if (action == SOURCE) {
                    require(op.getBoolean("source"))
                    JSONObject().put("id",name).put("name",row?.path ?: cards.pathOf(name))
                        .put("revision",version).put("source",source).apply {
                            if (row!=null && (source.contains("<table",ignoreCase=true) || '|' in source)) {
                                val html=com.mindtravel.reduction.plugin.standard.cards.format.CardDocument.from(source)
                                if (html.contains("<table",ignoreCase=true)) {
                                    try {
                                        val directory=blocks.directory(html,row.id.value,row.lifecycleRevision())
                                        val blockRows = directory.getJSONArray("blocks")
                                        val tables=(0 until blockRows.length()).map(blockRows::getJSONObject).filter { it.has("tableRef") }
                                        if (tables.isNotEmpty()) put("tableDirectory",JSONObject()
                                            .put("revision",directory.getString("revision")).put("tables",JSONArray(tables)))
                                    } catch (_:IllegalArgumentException) {
                                        put("tableDirectoryError","无法解析组件目录，请核对当前 HTML 结构。")
                                    }
                                }
                            }
                        }.toString()
                } else synchronized(cards) {
                    require(op.getBoolean("render") && op.optString("revision",version) in setOf(version,contentRevision) && cards.document(name) == source) { CARD_VERSION_CHANGED }
                    val page = op.optInt("page",1)
                    require(page > 0) { "page 从 1 开始" }
                    val view = op.optString("view","public")
                    require(view in setOf("author","public")) { "view 选 author 或 public" }
                    val (picture,count) = files.preview(name,source,page,view == "author")
                    check(cards.document(name) == source) { CARD_VERSION_CHANGED }
                    images = listOf(picture)
                    JSONObject().put("revision",version).put("view",view).put("page",page).put("pages",count).toString()
                }
            }
            EXPORT -> {
                val format = CardExportRoutes.requireFor(op.getString("export"), CardExportRoutes.Host.WINDOWS).id
                require(format == "png" || !op.has("page")) { "page 只用于 PNG 导出" }
                val page = op.optInt("page",1)
                require(page > 0) { "page 从 1 开始" }
                val (path, copied) = files.exportToClipboard(name, format, commit)
                check(copied) { "文件已导出到 $path，剪贴板写入失败" }
                if (format != "png") path else {
                    val (picture,count) = files.exportedPage(File(path),page)
                    images = listOf(picture)
                    "$path（画面 $page/$count）"
                }
            }
            ATTACHMENTS -> { require(op.getBoolean("attachments")); JSONArray(entries().keys.toList()).toString() }
            READ -> {
                val result = fileAction("read","id",resolve(op.getString("read")).getString("id"))
                images = storage.pictures()
                val meta = runCatching { JSONObject(result) }.getOrNull()
                if (meta?.has("original")==true) meta.optString("status","已读取") else result
            }
            IMPORT, IMPORT_MARKDOWN -> {
                val key = if (op.has("importMarkdown")) "importMarkdown" else "import"
                val mounts = requireNotNull(sources) { "未配置目录挂载" }
                val folders = JSONArray(mounts.folders())
                val folder = if (op.has("source")) op.getString("source") else
                    (0 until folders.length()).map { folders.getString(it) }.filter { cards.pathOf(name).startsWith("$it/") }
                        .maxByOrNull { it.length } ?: error("请指定 source 卡片目录")
                val file = scopedFile(mounts.resolve(folder,op.getString(key),settings).path)
                commit?.requireSource(file)
                require(file.isFile) { "导入目标必须是文件" }
                if (key == "importMarkdown") {
                    require(file.extension.lowercase() in setOf("md","markdown")) { "需要 Markdown 文件" }
                    val target = CardWriteTarget.read(cards,name,allowCreate=true)
                    if (target.cardId != null) requireRevision(op,target)
                    val document = com.mindtravel.reduction.plugin.standard.cards.format.CardDocument.from(java.nio.file.Files.newInputStream(file.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS).bufferedReader(Charsets.UTF_8).use { it.readText() })
                    requireSaved(commit.save(cards,target,document))
                    "已导入 CARD"
                } else {
                    synchronized(cards) { fileAction("import","path",file.path) }
                    "已挂载"
                }
            }
            ATTACH -> synchronized(cards) {
                require(!cards.isProgramCard(name)) { "这是程序生成的只读卡片" }
                val path = op.getString("attach")
                val file = scopedFile(path)
                val slides = file.extension.lowercase() in setOf("html","htm") && file.isFile &&
                    runCatching { CardDeliveryEvidence.SLIDES.acceptsHtml(file.readText()) }.getOrDefault(false)
                if (slides) requireRevision(op,CardWriteTarget.read(cards,name))
                val imported = JSONObject(fileAction("import","path",path))
                if (slides) {
                    val target = CardWriteTarget.read(cards,name)
                    val source = requireNotNull(target.source)
                    val doc = Jsoup.parse(com.mindtravel.reduction.plugin.standard.cards.format.CardDocument.from(source))
                    doc.outputSettings().prettyPrint(false)
                    doc.body().appendElement("section")
                        .attr("data-card-attachment-block","")
                        .attr("data-slides","")
                        .appendElement("a")
                        .attr("data-asset","a_" + imported.getString("id"))
                        .text(imported.getString("name"))
                    val output = com.mindtravel.reduction.plugin.standard.cards.format.CardDocument.from(
                        "<!doctype html>\n" + doc.child(0).outerHtml())
                    requireSaved(commit.save(cards,target,output))
                }
                "已挂载"
            }
            ATTACHMENT_DELETE -> synchronized(cards) {
                val cardId = cards.idOf(name).value
                val attachmentId = resolve(op.getString("id")).getString("id")
                val revision = op.optString("revision").takeIf(String::isNotBlank)
                    ?: throw ToolProblem("invalid_arguments", CARD_VERSION_REQUIRED)
                val operationId = "attachment-delete:$attachmentId:$revision"
                commit.edit(cards,name) {
                    cards.deleteAttachment(name, attachmentId, revision, operationId)
                }.toString()
            }
            SVG -> {
                update(JSONObject().put("type","svg").put("svg",op.getString("svg")))
            }
            MEDIA -> cards.batch {
                val value = op.getString("media")
                val imported = File(value).isAbsolute || Regex("""^[A-Za-z]:[\\/].*""").matches(value)
                requireCurrentRevision(op.has("at"), op.optString("revision"), CardWriteTarget.read(cards,name))
                val id = when {
                    imported -> JSONObject(fileAction("import","path",value)).getString("id")
                    cards.mediaFile(value) != null -> value
                    else -> resolve(value).getString("id")
                }
                // Saving the attachment advances the card version; the body write in the same transaction uses that new version.
                val revision = if (imported) cards.lifecycleRevision(name) else op.optString("revision").takeIf { op.has("revision") }
                update(JSONObject().put("type","media").put("id",id).put("caption",op.optString("caption")), revision)
            }
            ROW, REF, TARGET -> update(op)
            QUOTE -> update(op.put("type","quote"))
            TIMELINE -> update(op.put("type","timeline"))
            ROWS -> update(op.put("type","table"))
            URL -> update(op.put("type","link"))
            TEXT -> update(op.put("type","text"))
        }
    }
    private fun tableOperation(name:String, op:JSONObject, action:CardAction, commit:CardCommit?):String {
        require(libraryEditing) { "当前入口未开放表格协议" }
        if (action != TABLE_RECONCILE && op.optString("revision").isBlank())
            throw ToolProblem("invalid_arguments", CARD_VERSION_REQUIRED)
        CardTableProtocol.validate(op)
        val card = cards.resolve(name) ?: throw ToolProblem("not_found","卡片不存在")
        val id = card.id.value
        if (action == TABLE_RECONCILE) {
            val token = op.getString("operationId")
            return cards.cardTransaction {
                val receipt = tableEditReceipt(id,token)
                JSONObject().put("operationId",token).put("status",if(receipt!=null) "confirmed" else "no_receipt")
                    .put("receipt",receipt).put("next",if(receipt!=null) "已提交；需要当前值时读取 blocks。" else "先读 blocks 核对当前原值和版本；相同请求可安全重发。").toString()
            }
        }
        if(action == TABLE_DESCRIBE) return cards.cardTransaction {
            val target = CardWriteTarget.read(cards,id)
            if(target.revision!=op.getString("revision")) throw ToolProblem("version_conflict", CARD_VERSION_CHANGED)
            val source=requireNotNull(target.content)
            try { CardComponents.apply(JSONObject().put("source",source).put("cardId",id)
                .put("change",JSONObject(op.toString()).put("revision",revision(source))))
                .put("revision",target.revision).toString() }
            catch(e:CardTableProblem) { throw ToolProblem(e.code,e.message.orEmpty()) }
        }
        val token = CardTableProtocol.operationId(id,op)
        return cards.batch {
            commit?.beforeWrite()
            commit?.check(id)
            val receipt = cards.cardTransaction {
                retryableCardWrite("table:$id:$token",JSONArray().put(token)) {
                    val target = CardWriteTarget.read(cards,id)
                    if (target.revision != op.getString("revision")) throw ToolProblem("version_conflict", CARD_VERSION_CHANGED)
                    val source = requireNotNull(target.content)
                    val change = JSONObject(op.toString()).put("revision",revision(source))
                    val result = try {
                        CardComponents.apply(JSONObject().put("source",source).put("cardId",id).put("change",change))
                    } catch (e:CardTableProblem) { throw ToolProblem(e.code,e.message.orEmpty()) }
                    val output = result.remove("source") as String
                    if (commit.save(cards,target,output) != "saved") throw ToolProblem("version_conflict", CARD_VERSION_CHANGED)
                    result.put("status","saved").put("revision",cards.lifecycleRevision(id)).put("operationId",token).put("cardId",id)
                }.first
            }
            commit?.check(id)
            receipt.toString()
        }
    }
}
