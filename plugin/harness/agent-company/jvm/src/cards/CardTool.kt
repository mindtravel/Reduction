package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.card.CardComponents.revision
import com.mindtravel.reduction.card.CardExportRoutes

import com.mindtravel.reduction.personal.lifecycleRevision
import com.mindtravel.reduction.feature.chat.data.path
import com.mindtravel.reduction.model.chat.JsonType

import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.feature.chat.data.CardRepository
import com.mindtravel.reduction.core.tool.ChatTool
import com.mindtravel.reduction.model.chat.ChatImage
import com.mindtravel.reduction.model.chat.ToolParam
import com.mindtravel.reduction.model.chat.ToolSpec
import com.mindtravel.reduction.feature.chat.model.tools.cardOperation
import com.mindtravel.reduction.feature.chat.model.tools.CARD_COMPONENT_GUIDE
import com.mindtravel.reduction.desktop.CardAction.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class CardTool(private val cards: CardRepository, private val files: CardFiles, private val settings: AppSettings, private val sources: CardSources? = null, private val libraryRoot:File?=null) : ChatTool {
    internal fun managed(policy: WorkspaceCardPolicy) = ManagedCardOperations(cards,policy)

    private val libraryEditing=libraryRoot!=null
    private val storage = files.tool(settings)
    private val blocks = CardBlocksTool(cards)
    private var images = emptyList<ChatImage>()
    override fun pictures() = images.also { images = emptyList() }
    override val spec: ToolSpec get() = if (libraryEditing) baseSpec.copy(
        description = listOf(baseSpec.description, com.mindtravel.reduction.harness.prompts.PromptPack.resource("workflow/personal-card").body).filter(String::isNotBlank).joinToString("\n")
    ) else baseSpec

    private val baseSpec = ToolSpec("card", "读完整 CARD 源码与版本号，按组件编辑，查看同版本渲染图。", listOf(
        ToolParam("card", "卡片 ID 或用于查找的全名；列目录时可省略", required=!libraryEditing),
        ToolParam("do", "操作字段都放入 do 对象。省略 do 读全文。私人标注用 {\"note\":\"唯一原文\"}；看自己的卡用 {\"render\":true,\"view\":\"author\"}；看公开效果用 {\"render\":true}。长图用 page 翻页。{help:true} 查看组件写法；{blocks:true} 取编辑位置。", false, jsonType = JsonType.Object, fields=listOf(
            ToolParam("comment","写入新的批注正文；可用 quote 选中唯一段落，或用 pdf 与 page 标注附件原页",false),
            ToolParam("quote","被批注的卡片原文，或 PDF 页上的摘录",false),
            ToolParam("pdf","本卡有多个 PDF 时，用附件名或编号指定要批注的版本",false),
            ToolParam("note","要标为私人标注的现有单行原文。转换 {note:原文} 时只传括号内的原文，不带 note:。",false),
            ToolParam("private","与当前 ref 一起设置完整组件隐私；true 包裹，false 仅解除所选私密容器",false,jsonType=JsonType.Boolean),
            ToolParam("components","新建私密组的子组件数组。每项有 type；media 使用本卡附件 id；private 可继续含 components。",false,jsonType=JsonType.Array,items=JsonType.Object),
            ToolParam("ref","组件引用。block.move 用 ref 指定源组件，可与 note 同传以限定标注范围。先用 blocks 取当前 ref。",false),
            ToolParam("move","移动已有独立组件：先用 {blocks:true} 取当前 ref，再用 {move:源ref,at:{after:目标ref}} 或 before。新增图片才用 media。",false),
            ToolParam("at","插入位置。先用 {blocks:true} 取得当前 ref。例：{\"media\":\"图片编号\",\"at\":{\"after\":\"当前ref\"}}。before 和 after 只选一个。",false,jsonType = JsonType.Object,fields=listOf(
                ToolParam("before","插在此组件前",false), ToolParam("after","插在此组件后",false)
            )),
            ToolParam("blocks","true 获取当前组件引用",false,jsonType = JsonType.Boolean),
            ToolParam("render","true 查看渲染图",false,jsonType = JsonType.Boolean),
            ToolParam("view","渲染时 author 含私人标注，public 为公开画面；编辑表格时可取 table、share、bar。",false)
        ) + if(libraryEditing)listOf(
            ToolParam("export","导出卡片",false,CardExportRoutes.formats(CardExportRoutes.Host.WINDOWS)),
            ToolParam("source","true 读取完整 CARD 正文及其版本",false,jsonType=JsonType.Boolean),
            ToolParam("deliver","true 将指定现有卡片的链接与当前版本交付给 Assistant。成功写入的卡片自动列入交付。",false,jsonType=JsonType.Boolean),
            ToolParam("help","true 查看完整组件编辑方法",false,jsonType=JsonType.Boolean),
            ToolParam("attachments","true 列出这张卡的附件",false,jsonType=JsonType.Boolean),
            ToolParam("read","读取指定附件",false),ToolParam("attach","挂载工作区内的文件",false),
            ToolParam("list","true 列出卡片名，folder 可限定目录",false,jsonType=JsonType.Boolean),
            ToolParam("folder","逻辑目录",false),
            ToolParam("create","新卡的完整 HTML 或 Markdown 正文",false),
            ToolParam("replace","替换整卡的 HTML 或 Markdown 正文，需要当前 revision",false),
            ToolParam("githubActivity","公开仓库 owner/repo。须启用 github_repository；将全部 Issue 和 PR 写入命名卡或按 ID 刷新同一卡的自动区，保留手写内容。",false),
            ToolParam("action","card.move 移动或改名，card.delete 放入回收保留区，card.restore 以删除凭据恢复；block.move 仅移动卡内组件",false,choices=listOf("card.move","card.delete","card.restore","block.move")),
            ToolParam("from","可选，源卡当前规范全名",false),
            ToolParam("to","移动的目标完整卡名（含目录）；恢复省略表示恢复原路径",false),
            ToolParam("trashId","恢复需要删除动作返回的这一份删除凭据",false),
            ToolParam("revision","替换正文使用 source.revision，移动或删除使用 source.lifecycleRevision",false),
            ToolParam("text","文本内容或替换内容",false),ToolParam("target","唯一的原文片段",false),
            ToolParam("media","已有媒体编号或附件名",false),ToolParam("caption","图注",false)
        ) else emptyList())
    ))


    internal fun pdfAttachment(name:String, selector:String?): PdfSource {
        require(libraryEditing && cards.document(name) != null) { "卡片不存在" }
        val list = JSONArray(storage.execute(JSONObject().put("action","list").put("card",name).toString()))
        val pdfs = list.objects().filter { it.getString("type") == "application/pdf" || it.getString("name").endsWith(".pdf",true) }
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

    internal fun execute(argumentsJson: String, delivery: ((String,CardSnapshot?) -> Unit)?): String =
        execute(argumentsJson, null, delivery)

    internal fun execute(argumentsJson: String, commit: CardCommit?, delivery: ((String,CardSnapshot?) -> Unit)?): String {
        images = emptyList()
        val args = JSONObject(argumentsJson)
        val name = args.optString("card")
        val raw = cardOperation(args) ?: JSONObject().put("source", true)
        val op = if (raw.optString("action") == "block.move") {
            require(raw.keySet() == setOf("action","ref","at")) { "block.move 需要 ref 和 at" }
            JSONObject().put("move",raw.getString("ref")).put("at",raw.getJSONObject("at"))
        } else raw
        val action = CardAction.decode(op)
        require(action !in setOf(CARD_MOVE,CARD_DELETE,CARD_RESTORE,RENAME,DELETE)) { "整卡移动、删除和恢复需要通过已授权的工作区执行" }
        if (action == DELIVER) {
            require(libraryEditing && delivery != null && op.keySet()==setOf("deliver") && op.getBoolean("deliver"))
            val row = requireNotNull(cards.resolve(name)) { "卡片不存在" }
            val card = cards.deliverySnapshot(row.id.value)
            commit?.check(row.id.value)
            delivery(row.id.value,card)
            return card.receipt.toString()
        }
        if (action == CREATE) {
            require(libraryEditing && op.keySet() == setOf("create"))
            val path = requireNotNull(CardRepository.cleanName(name))
            cards.agentEditable(path,creatingDraft=true)
            val document = com.mindtravel.reduction.feature.chat.data.CardDocument.from(op.getString("create"))
            val id = commit.edit(cards,path) { cards.create(path,document,id=commit?.creationId ?: com.mindtravel.reduction.personal.CardId.new()) }
            delivery?.invoke(id.value,cards.deliverySnapshot(id.value))
            return JSONObject().put("status","created").put("id",id.value).put("name",path).toString()
        }
        val row = if(name.isEmpty() || action == LIST) null else cards.resolve(name)
        val reference = row?.id?.value ?: name
        if (delivery == null || action.effect != CardEffect.EDIT) return operate(reference,op,action,commit)
        val result = operate(reference,op,action,commit)
        val after = cards.resolve(reference)
        commit?.check(after?.id?.value ?: reference)
        delivery(after?.id?.value ?: reference,after?.let { cards.deliverySnapshot(it.id.value) })
        return result
    }

    private fun operate(name:String,op:JSONObject,action:CardAction,commit:CardCommit?):String {
        val request = JSONObject().put("card", name)
        val keys = op.keySet()
        if(action.effect == CardEffect.EDIT)com.mindtravel.reduction.feature.chat.data.WorkflowPromptCards.requireAgentEditable(cards.pathOf(name),creatingDraft=op.has("create"))
        if(op.has("rename"))com.mindtravel.reduction.feature.chat.data.WorkflowPromptCards.requireAgentEditable(op.getString("rename"))
        fun only(vararg fields: String) = require(fields.toSet().containsAll(keys)) { "操作含多余字段，请每次指定一种意图" }
        fun scopedFile(path:String):File {
            val source=File(path)
            if(libraryRoot==null)return source
            val base=libraryRoot.canonicalFile
            val resolved=(if(source.isAbsolute)source else File(base,path)).canonicalFile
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
        fun resolve(label: String) = entries()[label] ?: error("未唯一匹配文件，请查看附件清单")
        fun update(change: JSONObject): String {
            if (op.has("at")) change.put("at",op.get("at"))
            return blocks.execute(request.put("change", change).toString(),commit)
        }
        if(action == LIST){
            require(libraryEditing)
            only("list","folder");require(op.getBoolean("list"))
            val folder=op.optString("folder").trimEnd('/')
            val personalCards = cards.list().filter { card ->
                !cards.isProgramCard(card.id) && (folder.isEmpty() || card.name.startsWith("$folder/"))
            }
            return JSONArray(personalCards.map { JSONObject().put("id",it.id).put("name",it.name) }).toString()
        }
        require(name.isNotBlank()) { "请指定卡片名" }
        if (action == REPLACE) return synchronized(cards) {
            require(libraryEditing && !cards.isProgramCard(name))
            only("replace","revision")
            val target = CardWriteTarget.read(cards,name)
            val current = requireNotNull(target.source)
            if (revision(current) != op.getString("revision")) throw com.mindtravel.reduction.core.tool.ToolProblem("version_conflict","正文已变化，请重新读取")
            val document = com.mindtravel.reduction.feature.chat.data.CardDocument.from(op.getString("replace"))
            check(commit.save(cards,target,document) == "saved") { "未能保存修改" }
            "已保存"
        }
        return when (action) {
            DELIVER, LIST, CREATE, REPLACE, GITHUB_ACTIVITY, RENAME, DELETE, CARD_MOVE, CARD_DELETE, CARD_RESTORE -> error("Operation already dispatched: $action")
            MOVE -> {
                only("move","at")
                require(op.optJSONObject("at") != null) { "移动需要 at:{after:ref} 或 at:{before:ref}" }
                update(op)
            }
            PRIVATE -> { only("ref","private"); require(op.has("ref")); update(op) }
            COMPONENTS -> {
                only("components","at")
                update(JSONObject().put("type","private").put("components",op.getJSONArray("components")))
            }
            HELP -> {
                only("help")
                val formats = CardExportRoutes.formats(CardExportRoutes.Host.WINDOWS).joinToString("/")
                CARD_COMPONENT_GUIDE + " 编辑用 {target,text} 或 {ref,old,text}，插入用 at:{after:当前ref} 或 at:{before:当前ref}，省略 at 追加到末尾。移动已有组件用 {action:block.move,ref:源ref,at:{after:目标ref}}，移动整卡用 {action:card.move,to:新全名,revision:lifecycleRevision}。先读 blocks，以附件 ID 和图注辨认图片。隐私包裹或单层解除用 {ref,private:true/false}；新建私密组用 {components:[{type:text,text:私密说明},{type:media,id:本卡附件ID}]}。批注 {comment,quote?}，PDF 页批注 {pdf,page,comment,quote?}。新增私人标注 {note}；限定组件用 {ref,note}，原文须逐字匹配；修改可用 {target:私人标注内唯一原文,text:替换文字}。附件 {attachments:true}，导出 {export:$formats}。"
            }
            BLOCKS -> { only("blocks"); blocks.execute(request.toString()) }
            COMMENT -> synchronized(cards) {
                val target = CardWriteTarget.read(cards,name)
                val source = requireNotNull(target.content)
                val edited = if (op.has("pdf") || op.has("page")) {
                    only("pdf","page","quote","comment")
                    val pdf = pdfAttachment(name,op.optString("pdf").ifEmpty { null })
                    val page = op.opt("page")
                    require(page is Int && page > 0)
                    org.apache.pdfbox.Loader.loadPDF(pdf.file).use { require(page <= it.numberOfPages) { "页码超出原件范围" } }
                    com.mindtravel.reduction.feature.chat.data.CardAnnotation.pdfComment(source,pdf.reference,page,pdf.label,
                        op.getString("comment").trim(),op.optString("quote").trim())
                } else com.mindtravel.reduction.feature.chat.data.CardAnnotation.comment(source,op)
                check(edited == source || commit.save(cards,target,edited) == "saved") { "卡片保存失败或正文已变化" }
                "已保存批注"
            }
            NOTE, DATE -> if (action == NOTE && op.has("ref")) {
                only("ref","note"); update(op)
            } else synchronized(cards) {
                val target = CardWriteTarget.read(cards,name)
                val source = requireNotNull(target.content)
                val edited = com.mindtravel.reduction.feature.chat.data.CardAnnotation.apply(source,op)
                check(commit.save(cards,target,edited) == "saved") { "程序生成的卡片只读或正文已变化" }
                "已保存"
            }
            SHARE -> { only("share"); require(op.getBoolean("share")); JSONArray("["+fileAction("export","format","html")+"]").getString(0) }
            SOURCE, RENDER -> {
                val row = cards.resolve(name)
                val source = row?.document ?: cards.document(name) ?: throw com.mindtravel.reduction.core.tool.ToolProblem("not_found","卡片不存在")
                val revision = revision(source)
                if (op.has("source")) {
                    only("source")
                    require(op.getBoolean("source"))
                    JSONObject().put("id",name).put("name",row?.path ?: cards.pathOf(name))
                        .put("revision",revision).put("source",source).put("lifecycleRevision",row?.lifecycleRevision()).toString()
                } else synchronized(cards) {
                    only("render","revision","page","view")
                    require(op.getBoolean("render") && op.optString("revision",revision) == revision && cards.document(name) == source) { "正文版本已变化，请重新读取" }
                    val page = op.optInt("page",1)
                    require(page > 0) { "page 从 1 开始" }
                    val view = op.optString("view","public")
                    require(view in setOf("author","public")) { "view 选 author 或 public" }
                    val (picture,count) = files.preview(name,source,page,view == "author")
                    check(cards.document(name) == source) { "正文已更新，请重新读取" }
                    images = listOf(picture)
                    JSONObject().put("revision",revision).put("view",view).put("page",page).put("pages",count).toString()
                }
            }
            EXPORT -> {
                val format = CardExportRoutes.requireFor(op.getString("export"), CardExportRoutes.Host.WINDOWS).id
                if (format == "png") only("export","page") else only("export")
                val page = op.optInt("page",1)
                require(page > 0) { "page 从 1 开始" }
                val (path, copied) = files.exportToClipboard(settings, name, format, commit)
                check(copied) { "文件已导出到 $path，剪贴板写入失败" }
                if (format != "png") path else {
                    val (picture,count) = cardPngPage(File(path),page)
                    images = listOf(picture)
                    "$path（画面 $page/$count）"
                }
            }
            ATTACHMENTS -> { only("attachments"); require(op.getBoolean("attachments")); JSONArray(entries().keys.toList()).toString() }
            READ -> {
                only("read")
                val result = fileAction("read","id",resolve(op.getString("read")).getString("id"))
                images = storage.pictures()
                val meta = runCatching { JSONObject(result) }.getOrNull()
                if (meta?.has("original")==true) meta.optString("status","已读取") else result
            }
            IMPORT, IMPORT_MARKDOWN -> {
                val key = if (op.has("importMarkdown")) "importMarkdown" else "import"
                only(key,"source")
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
                    val document = com.mindtravel.reduction.feature.chat.data.CardDocument.from(java.nio.file.Files.newInputStream(file.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS).bufferedReader(Charsets.UTF_8).use { it.readText() })
                    val status = commit.save(cards,target,document)
                    check(status == "saved") { "导入失败：$status" }
                    "已导入 CARD"
                } else {
                    synchronized(cards) { fileAction("import","path",file.path) }
                    "已挂载"
                }
            }
            ATTACH -> { only("attach"); synchronized(cards) { require(!cards.isProgramCard(name)) { "这是程序生成的只读卡片" };fileAction("import","path",op.getString("attach")) }; "已挂载" }
            SVG -> {
                only("svg","at")
                update(JSONObject().put("type","svg").put("svg",op.getString("svg")))
            }
            MEDIA -> cards.batch {
                only("media","caption","at")
                val value = op.getString("media")
                val imported = File(value).isAbsolute || Regex("""^[A-Za-z]:[\\/].*""").matches(value)
                val id = when {
                    imported -> JSONObject(fileAction("import","path",value)).getString("id")
                    cards.mediaFile(value) != null -> value
                    else -> resolve(value).getString("id")
                }
                update(JSONObject().put("type","media").put("id",id).put("caption",op.optString("caption")))
            }
            ROW -> { only("row","table","column","text"); update(op) }
            REF, TARGET -> { only(if(op.has("target")) "target" else "ref","text","view","old"); update(op) }
            QUOTE -> { only("quote","source","at"); update(op.put("type","quote")) }
            TIMELINE -> { only("timeline","at"); update(op.put("type","timeline")) }
            ROWS -> { only("rows","columns","caption","view","at"); update(op.put("type","table")) }
            URL -> { only("url","text","at"); update(op.put("type","link")) }
            TEXT -> { only("text","style","at"); update(op.put("type","text")) }
        }
    }
}
