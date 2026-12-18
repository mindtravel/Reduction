package com.mindtravel.reduction.checks.desktopwindows.integration.cards

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime

import com.mindtravel.reduction.plugin.standard.cards.testCards
import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.ManagedCardOperations

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools

import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool

import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.card.CardAction
import com.mindtravel.reduction.runtime.api.card.CardEffect
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.validateModelCalls
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** Exercise the registered tool, live grants and stored bytes, rather than calling the pure component API. */
object CardComponentOperationsContract {
    @JvmStatic fun main(args: Array<String>) {
        val output=File(args.single()).absoluteFile
        val root=Files.createTempDirectory("card-component-tool-").toFile()
        val scenarios=JSONArray()
        try {
            val f=Fixture(root)
            fun record(name:String,event:String,result:ToolExecution,saved:Boolean=true, details:JSONObject?=null) {
                check((result.status==ToolExecution.Status.SUCCEEDED)==saved) { "$name: ${result.text}" }
                val evidence=JSONObject().put("status",result.status.name).put("errorCode",result.errorCode).put("result",result.text)
                    .put("storedBody",f.body()).put("attachments",JSONArray(f.cards.listAttachments(f.id).map { it.id.value }))
                details?.let { evidence.put("details",it) }
                val observed=JSONObject().put("event",event).put("state",if(saved) "Saved" else "Rejected").put("evidence",evidence)
                scenarios.put(JSONObject().put("id",name).put("records",JSONArray().put(observed)))
            }
            val initialRef=f.ref("p")
            val wrapped=f.call(JSONObject().put("ref",initialRef).put("private",true))
            check(Jsoup.parse(f.body()).selectFirst("card-private > p")?.text()=="public")
            record("registered-wrap","CO01",wrapped)
            val unwrapped=f.call(JSONObject().put("ref",f.ref("card-private")).put("private",false))
            check(Jsoup.parse(f.body()).select("card-private").isEmpty())
            record("registered-unwrap","CO02",unwrapped)

            val group=JSONObject().put("components",JSONArray()
                .put(JSONObject().put("type","text").put("text","private group"))
                .put(JSONObject().put("type","private").put("components",JSONArray(f.media.map { ref ->
                    JSONObject().put("type","media").put("id",ref.id.value)
                }))))
            val grouped=f.call(group)
            val doc=Jsoup.parse(f.body())
            check(doc.select("card-private card-private img,card-private card-private audio,card-private card-private video").size==3)
            check(f.media.all { ref -> doc.select("card-private [data-asset]").any { it.attr("data-asset")=="a_${ref.id.value}" } })
            record("registered-nested-media","CO03",grouped)

            val ref=f.entries().first { it.getString("tag")=="p" && !it.getBoolean("private") }.getString("ref")
            val before=f.cards.resolve(f.id)
            f.grant=f.grant.copy(card=setOf("read"))
            for ((name,op) in listOf("wrap" to JSONObject().put("ref",ref).put("private",true),
                "unwrap" to JSONObject().put("ref",f.entries().first { it.getBoolean("privacyContainer") }.getString("ref")).put("private",false),
                "group" to group)) {
                val denied=f.call(op)
                check(denied.errorCode=="permission" && f.cards.resolve(f.id)==before)
                record("permission-$name","CO04",denied,false)
            }
            check(listOf("private","components").none(f.operationProperties()::has))
            f.grant=f.grant.copy(card=setOf("read","edit","export","deliver"))

            val stale=f.call(JSONObject().put("ref",initialRef).put("private",true))
            check(stale.status==ToolExecution.Status.FAILED && stale.text.contains("stale_ref") && f.cards.resolve(f.id)==before)
            record("stale-component","CO05",stale,false)

            val foreign=f.cards.create("Foreign/Original","foreign").value
            val foreignMedia=f.cards.attach(foreign,"foreign.png","image/png",byteArrayOf(1,2,3).inputStream())
            for (badId in listOf(foreignMedia.id.value,"0".repeat(32))) {
                val unsafe=JSONObject().put("components",JSONArray().put(JSONObject().put("type","private")
                    .put("components",JSONArray().put(JSONObject().put("type","media").put("id",badId)))))
                val denied=f.call(unsafe)
                check(denied.status==ToolExecution.Status.FAILED && denied.text.contains("附件不在此卡片") && f.cards.resolve(f.id)==before)
                record("foreign-media-$badId","CO06",denied,false)
            }

            run {
                val start="<card-private>"
                val end="</card-private>"
                f.reset("<p>public ${start}original note$end</p>")
                val exact=f.call(JSONObject().put("target","original note").put("text","new note"))
                check(f.body().contains("${start}new note$end"))
                record("plain-note-exact","CO07",exact)
                val part=f.call(JSONObject().put("target","new").put("text","changed"))
                check(f.body().contains("${start}changed note$end"))
                record("plain-note-substring","CO07",part)
                val noted=f.entries().single { it.getBoolean("privacyContainer") }.getString("ref")
                val byRef=f.call(JSONObject().put("ref",noted).put("old","note").put("text","memo"))
                check(f.body().contains("${start}changed memo$end"))
                record("plain-note-ref","CO07",byRef)
            }

            val image="<img data-asset='a_${f.media.first().id.value}' alt='original'>"
            f.reset("<p>before</p>$image<p>after</p>")
            val inserted=f.call(JSONObject().put("text","inserted").put("at",JSONObject().put("after",f.ref("img"))))
            check(f.body().contains("$image<p>inserted</p>"))
            record("bare-image-anchor","CO08",inserted)
            val first=f.entries().first().getString("ref")
            val moved=f.call(JSONObject().put("action","block.move").put("ref",f.ref("img")).put("at",JSONObject().put("before",first)))
            check(f.body().contains("<body>$image<p>before</p>"))
            check(f.cards.openOriginal(f.media.first().id).use { it.readBytes() }.contentEquals(byteArrayOf(1,2,3)))
            record("bare-image-move","CO08",moved)

            val documentedFields=setOf("style","old","page","date","svg","timeline","rows","columns","row","table","column","url","import","importMarkdown")
            check(f.operationProperties().keySet().containsAll(documentedFields)) {
                "Registered CARD declaration omits documented fields: ${documentedFields-f.operationProperties().keySet()}"
            }
            val headingHelp = f.modelCall(JSONObject().put("help", true))
            check(headingHelp.status == ToolExecution.Status.SUCCEEDED &&
                headingHelp.text.contains("""{"text":"小标题","style":"h2"}""") &&
                headingHelp.text.contains("纯文本") && headingHelp.text.contains("核对 tag") &&
                headingHelp.text.contains("ref 或 target 只改原组件内容"))
            f.validate(JSONObject().put("importMarkdown", "report.md").put("source", "Allowed"))
            for (style in listOf("h1","h2","h3")) {
                f.reset("<p>Before title</p>")
                val added=f.modelCall(JSONObject().put("text","Title $style").put("style",style))
                val saved=Jsoup.parse(f.body())
                check(saved.select(style).single().text()=="Title $style")
                check(f.entries().last().getString("tag")==style)
                record("registered-heading-$style","CO09",added,details=JSONObject()
                    .put("declaration",f.declaration()).put("requestedStyle",style).put("modelValidated",true))
            }
            f.reset("<p>Before literal</p>")
            val literal=f.modelCall(JSONObject().put("text","## Literal Markdown marker"))
            check(Jsoup.parse(f.body()).select("h1,h2,h3").isEmpty())
            check(Jsoup.parse(f.body()).select("p").last()!!.text()=="## Literal Markdown marker")
            record("registered-literal-text","CO09",literal,details=JSONObject()
                .put("declaration",f.declaration()).put("requestedStyle","p").put("modelValidated",true))

            f.reset("<p>Comment target</p>")
            val quote=f.modelCall(JSONObject().put("quote","Exact quotation < original").put("source","https://example.org/report"))
            val quoted=Jsoup.parse(f.body()).select("blockquote[cite]").single()
            check(quoted.attr("cite")=="https://example.org/report" && quoted.selectFirst("p")!!.text()=="Exact quotation < original")
            check(quoted.selectFirst("a")!!.attr("href")=="https://example.org/report")
            val beforeRead=f.body()
            val read=f.modelCall(JSONObject().put("source",true))
            check(read.status==ToolExecution.Status.SUCCEEDED && JSONObject(read.text).getString("source")==beforeRead && f.body()==beforeRead)
            val comment=f.modelCall(JSONObject().put("comment","Annotation remains a comment").put("quote","Comment target"))
            check(comment.status==ToolExecution.Status.SUCCEEDED)
            val commented=Jsoup.parse(f.body())
            check(commented.select("blockquote[cite]").size==1 && commented.select("[data-card-comment]").single().text().contains("Annotation remains a comment"))
            record("registered-cited-quote","CO10",quote,details=JSONObject().put("declaration",f.declaration())
                .put("sourceReadbackMatched",true).put("commentPrecedenceMatched",true).put("modelValidated",true))

            f.reset("<p>Keep paragraph</p>")
            val originalBody=f.body()
            val invalidStyle=JSONObject().put("text","Never write").put("style","script")
            check(runCatching { f.validate(invalidStyle) }.isFailure) { "Invalid style passed the model schema" }
            check(f.call(invalidStyle).status==ToolExecution.Status.FAILED && f.body()==originalBody)
            for (selector in listOf("ref","target")) {
                val op=JSONObject().put(selector,if(selector=="ref")f.ref("p") else "Keep paragraph")
                    .put("text","Unchanged on failure").put("style","h2")
                val refused=f.modelCall(op)
                check(refused.status==ToolExecution.Status.FAILED && f.body()==originalBody)
                check(Jsoup.parse(f.body()).select("h1,h2,h3").isEmpty())
                record("no-restyle-through-$selector","CO11",refused,false,JSONObject()
                    .put("beforeBody",originalBody).put("selector",selector).put("modelValidated",true))
            }
            val revision = JSONObject(f.modelCall(JSONObject().put("source", true)).text).getString("revision")
            val replacement = originalBody.replace("<p>Keep paragraph</p>", "<h2>Keep paragraph</h2>")
            val replaced = f.modelCall(JSONObject().put("replace", replacement).put("revision", revision))
            check(replaced.status == ToolExecution.Status.SUCCEEDED && f.body() == replacement)
            check(f.entries().single().getString("tag") == "h2")

            // The declaration must describe the real nested cell/entry values, not merely name the fields.
            f.reset("<p>Numbers and dates</p>")
            val table=f.modelCall(JSONObject().put("rows",JSONArray().put(JSONArray().put("Subscriptions").put(12.5)))
                .put("columns",JSONArray().put("Item").put("Amount")).put("caption","Costs"))
            check(table.status==ToolExecution.Status.SUCCEEDED && Jsoup.parse(f.body()).select("tbody td").last()!!.text()=="12.5")
            val timeline=f.modelCall(JSONObject().put("timeline",JSONArray().put(JSONArray().put("Monday").put("Opened"))))
            check(timeline.status==ToolExecution.Status.SUCCEEDED && Jsoup.parse(f.body()).select("ol[data-timeline] li").single().text().contains("Opened"))

            val tableCases=verifyTableProtocol(f)
            f.grant=f.grant.copy(card=setOf("read"))
            val readonly=f.operationProperties()
            val editingFields=setOf("style","old","date","svg","timeline","rows","columns","row","table","column","url",
                "import","importMarkdown","private","components","comment","text","target","ref","media","attach","create","replace","changes","cellRef")
            check(readonly.getJSONObject("action").getJSONArray("enum").toString() == """["table.range.describe","table.reconcile"]""")
            check(readonly.keySet().intersect(editingFields).isEmpty()) { "Read-only declaration exposes edit fields: ${readonly.keySet().intersect(editingFields)}" }
            check(readonly.has("page") && readonly.has("render") && readonly.has("source"))
            val help=f.modelCall(JSONObject().put("help",true))
            check(help.status==ToolExecution.Status.SUCCEEDED)
            for (writeHint in listOf("style","components","card.move","card.delete","card.restore","importMarkdown","timeline","svg"))
                check(!help.text.contains(writeHint)) { "Read-only help advertises $writeHint" }
            val readOnlyBody=f.body()
            val deniedTitle=f.call(JSONObject().put("text","No write").put("style","h2"))
            check(deniedTitle.errorCode=="permission" && f.body()==readOnlyBody)
            record("permission-heading","CO04",deniedTitle,false)
            output.parentFile.mkdirs()
            output.writeText(JSONObject().put("schema",1).put("contract","card-component-operations").put("scenarios",scenarios)
                .put("tableCases",tableCases).toString(2))
            val repository=File(requireNotNull(System.getenv("REDUCTION_ROOT")))
            val process=ProcessBuilder("node",
                File(repository,"dev/checks/platform/windows/card-component-operations.mjs").path,
                "--trace",output.path).redirectErrorStream(true).start()
            val report=process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor()==0) { "CARD component state machine check failed:\n$report" }
            println("PASS registered CARD declarations, headings, literal text, citations, scoped help and component operations")
        } finally { root.deleteRecursively() }
    }

    private fun verifyTableProtocol(f:Fixture):JSONArray {
        val evidence=JSONArray()
        val t="<table><caption>任务</caption><thead><tr><th>事项</th><th>负责人</th></tr></thead>" +
            "<tbody><tr><td>重复</td><td>小李</td></tr><tr><td>重复</td><td></td></tr></tbody></table>"
        f.reset("<p data-test='before'>保留&nbsp;</p>$t$t<!--after-->")
        fun read()=JSONObject(f.modelCall(JSONObject().put("blocks",true)).text)
        fun tables(read:JSONObject)=read.getJSONArray("blocks").objects().filter { it.getString("tag")=="table" }
        fun cells(table:JSONObject)=table.getJSONArray("rows")
        fun token(row:JSONObject)=row.getString("operationId")
        fun query(id:String)=JSONObject(f.modelCall(JSONObject().put("action","table.reconcile").put("operationId",id)).text)
        val directory=read()
        val originals=tables(directory)
        val defaultRead=JSONObject(f.call(JSONObject().put("source",true)).text)
        val sourceIndex=defaultRead.getJSONObject("tableDirectory")
        check(sourceIndex.getString("revision")==directory.getString("revision") &&
            sourceIndex.getJSONArray("tables").similar(JSONArray(originals)))
        check(f.declaration().getJSONObject("function").getString("description").startsWith("编辑表格先调用"))
        val ref=originals.last().getString("tableRef")
        val firstCell=cells(originals.last()).getJSONArray(0).getJSONObject(1).getString("cellRef")
        val secondCell=cells(originals.last()).getJSONArray(1).getJSONObject(1).getString("cellRef")
        check(originals.size==2 && originals.first().getString("tableRef")!=ref)
        fun step(event:String,id:String,data:JSONObject){ evidence.put(data.put("event",event).put("id",id)) }
        val single=JSONObject().put("action","table.cell.replace").put("revision",directory.getString("revision"))
            .put("tableRef",ref).put("row",2).put("column","负责人").put("old","").put("text"," 王 & <李> ")
        val invalid=listOf(
            JSONObject(single.toString()).apply { remove("action") },
            JSONObject(single.toString()).apply { remove("old") },
            JSONObject(single.toString()).put("cellRef",secondCell),
            JSONObject(single.toString()).put("row",0),
            JSONObject(single.toString()).put("row","重复"),
            JSONObject(single.toString()).put("unexpected",true),
            JSONObject(single.toString()).put("action","table.nope"))
        val before=f.body()
        for (bad in invalid) check(runCatching { f.validate(bad) }.isFailure && f.body()==before)
        val first=JSONObject(f.modelCall(single).text)
        val after=f.body()
        val next=read()
        val edited=tables(next).last()
        val cell=cells(edited).getJSONArray(1).getJSONObject(1)
        check(edited.getString("tableRef")==ref && cell.getString("cellRef")==secondCell && cell.getString("text")==" 王 & <李> ")
        check(edited.getString("refScope")=="persistent")
        check(after.contains("<p data-test='before'>保留&nbsp;</p>$t") && after.contains("<!--after-->"))
        check(JSONObject(f.modelCall(single).text).similar(first) && f.body()==after)
        step("CT01","explicit-single",JSONObject().put("firstTableUnchanged",true).put("sameRef",cell.getString("cellRef")==secondCell)
            .put("readback",cell.getString("text")).put("schemaRejections",invalid.size))

        fun item(id:String,old:String,text:String)=JSONObject().put("cellRef",id).put("old",old).put("text",text)
        fun batch(vararg items:JSONObject)=JSONObject().put("action","table.cells.replace").put("tableRef",ref)
            .put("revision",next.getString("revision")).put("changes",JSONArray(items.toList()))
        val a=item(firstCell,"小李","陈"); val b=item(secondCell," 王 & <李> ","周")
        val malformedBatch=listOf(batch(),batch(JSONObject(a.toString()).put("row",1)),
            batch(JSONObject(a.toString()).apply { remove("old") }),batch(JSONObject(a.toString()).put("caption","不允许")))
        for (bad in malformedBatch) check(runCatching { f.validate(bad) }.isFailure && f.body()==after)
        fun rejected(op:JSONObject,code:String,caseId:String=code){
            val original=f.body()
            val response=f.modelCall(op)
            check(response.errorCode==code && f.body()==original) { "$code: ${response.text}" }
            step("CT03",caseId,JSONObject().put("code",response.errorCode).put("unchanged",f.body()==original))
        }
        rejected(batch(a,item(secondCell,"旧值错误","错误")), "old_mismatch")
        rejected(batch(a,a),"duplicate_cell")
        rejected(batch(item("c-missing","小李","错误")),"cell_ref_invalid")
        rejected(JSONObject(single.toString()).put("text","其他意图"),"version_conflict")
        rejected(JSONObject(single.toString()).put("revision",next.getString("revision")).put("column","不存在"),"column_not_unique")
        val edits=batch(a,b)
        val saved=JSONObject(f.modelCall(edits).text)
        val values=cells(tables(read()).last())
        check(values.getJSONArray(0).getJSONObject(1).getString("text")=="陈" && values.getJSONArray(1).getJSONObject(1).getString("text")=="周")
        step("CT02","batch",JSONObject().put("first","陈").put("second","周").put("receipt",saved))
        val changed=f.body()
        val doc=Jsoup.parse(changed)
        val tbody=doc.select("table").last()!!.selectFirst("tbody")!!
        tbody.prependChild(tbody.children().last()!!)
        f.cards.save(f.id,doc.outerHtml())
        val moved=tables(read()).last()
        check(moved.getString("tableRef")==ref && cells(moved).getJSONArray(0).getJSONObject(1).getString("cellRef")==secondCell)
        val held=f.body()
        val confirmed=query(token(saved))
        check(confirmed.getString("status")=="confirmed" && confirmed.getJSONObject("receipt").similar(saved))
        check(JSONObject(f.modelCall(edits).text).similar(saved) && f.body()==held)
        fun rejectOnTable(html:String, code:String, col:Any=1) {
            f.reset(html)
            val view=read()
            rejected(JSONObject().put("action","table.cell.replace").put("tableRef",tables(view).single().getString("tableRef"))
                .put("revision",view.getString("revision")).put("row",1).put("column",col).put("old","1").put("text","bad"),code)
        }
        rejectOnTable("<table><tr><td><b>1</b></td></tr></table>","cell_not_plain_text")
        for ((shape,markup) in mapOf(
            "colspan" to "<table><tr><td colspan='2'>1</td></tr></table>",
            "rowspan" to "<table><tr><td rowspan='2'>1</td><td>A</td></tr><tr><td>B</td></tr></table>",
            "nested" to "<table><tr><td>1</td><td><table><tr><td>inner</td></tr></table></td></tr></table>"
        )) {
            f.reset(markup)
            val view=read()
            val unsupported=tables(view).single()
            check(unsupported.getBoolean("tableEditable") == (shape!="nested"))
            val entry=cells(unsupported).getJSONArray(0).getJSONObject(0)
            check(entry.getBoolean("editable") == (shape!="nested"))
            val edit=item(entry.getString("cellRef"),"1","bad")
            for (action in listOf("table.cell.replace","table.cells.replace")) {
                val op=JSONObject().put("action",action).put("tableRef",unsupported.getString("tableRef"))
                    .put("revision",view.getString("revision"))
                if (action=="table.cells.replace") op.put("changes",JSONArray().put(edit))
                else edit.keySet().forEach { op.put(it,edit.get(it)) }
                if(shape=="nested") rejected(op,"table_structure_unsupported","$shape/$action")
                else {
                    f.reset(markup)
                    val fresh=read()
                    val target=tables(fresh).single()
                    val cellId=cells(target).getJSONArray(0).getJSONObject(0).getString("cellRef")
                    op.put("revision",fresh.getString("revision")).put("tableRef",target.getString("tableRef"))
                    if(action=="table.cells.replace") op.getJSONArray("changes").getJSONObject(0).put("cellRef",cellId)
                    else op.put("cellRef",cellId)
                    check(f.modelCall(op).status==ToolExecution.Status.SUCCEEDED)
                    check(cells(tables(read()).single()).getJSONArray(0).getJSONObject(0).getString("text")=="bad")
                }
            }
            f.reset(markup)
            rejected(JSONObject().put("row","1").put("text","bad"),"table_structure_unsupported","$shape/legacy-row")
        }
        f.reset("<table><tbody><tr><td></td><td></td></tr><tr><td></td><td>唯一</td></tr></tbody></table>")
        fun point(r:Int,c:Int)=JSONObject().put("row",r).put("column",c)
        fun structure(action:String,a:JSONObject,b:JSONObject):JSONObject {
            val d=read()
            return JSONObject().put("action",action).put("tableRef",tables(d).single().getString("tableRef"))
                .put("revision",d.getString("revision")).put("selection",JSONObject().put("start",a).put("end",b))
        }
        val originalTable=tables(read()).single()
        val retired=cells(originalTable).getJSONArray(1).getJSONObject(1).getString("cellRef")
        val anchorId=cells(originalTable).getJSONArray(0).getJSONObject(0).getString("cellRef")
        val merge=structure("table.merge",point(2,2),point(1,1))
        val merged=JSONObject(f.modelCall(merge).text)
        check(merged.getJSONArray("cells").getJSONObject(0).getString("text")=="唯一")
        check(JSONObject(f.modelCall(merge).text).similar(merged))
        check(query(token(merged)).getJSONObject("receipt").getString("revision")==merged.getString("revision"))
        val mergedCells=cells(tables(read()).single())
        check(mergedCells.getJSONArray(1).length()==0 && mergedCells.getJSONArray(0).getJSONObject(0).getInt("rowSpan")==2)
        val beforeDescribe=f.body()
        val description=JSONObject(f.modelCall(structure("table.range.describe",point(2,2),point(2,2))).text)
        check(description.getBoolean("partialMerge") && description.getJSONArray("anchors").length()==1 && f.body()==beforeDescribe)
        val split=JSONObject(f.modelCall(structure("table.unmerge",point(2,2),point(2,2))).text)
        val restoredCells=cells(tables(read()).single())
        check(split.getJSONArray("cells").length()==4 && restoredCells.getJSONArray(0).getJSONObject(0).getString("cellRef")==anchorId)
        check(restoredCells.getJSONArray(1).getJSONObject(1).getString("cellRef")!=retired)
        rejectOnTable("<table data-chart='bar'><tr><td>A</td><td>1</td></tr></table>","invalid_chart_value",2)
        val schema=JSONObject(f.modelCall(JSONObject().put("blocks",true)).text)
        val chart=tables(schema).single()
        val concurrent=JSONObject().put("action","table.cell.replace").put("tableRef",chart.getString("tableRef"))
            .put("revision",schema.getString("revision")).put("row",1).put("column",2).put("old","1")
        val started=java.util.concurrent.CountDownLatch(1)
        val writes=listOf("2","3").map { number ->
            java.util.concurrent.CompletableFuture.supplyAsync {
                started.await()
                number to f.modelCall(JSONObject(concurrent.toString()).put("text",number))
            }
        }
        started.countDown()
        val answers=writes.map { it.get(10,java.util.concurrent.TimeUnit.SECONDS) }
        val winner=answers.single { it.second.status==ToolExecution.Status.SUCCEEDED }.first
        check(answers.single { it.first!=winner }.second.errorCode=="version_conflict")
        check(Jsoup.parse(f.body()).select("td").last()!!.text()==winner)
        f.grant=f.grant.copy(card=setOf("read"))
        check(query(token(saved)).getString("status")=="confirmed" && f.call(edits).errorCode=="permission")
        check(runCatching { f.validate(edits) }.isFailure)
        f.grant=f.grant.copy(cardNames=emptySet())
        check(f.call(JSONObject().put("action","table.reconcile").put("operationId",token(saved))).errorCode=="permission")
        f.grant=f.grant.copy(cardNames=setOf("Allowed/Card"))
        f.grant=f.grant.copy(card=setOf("read","edit","export","deliver"))
        f.replaceCard()
        check(f.cards.save(f.id,held))
        val foreignEdit=JSONObject(edits.toString()).put("revision",read().getString("revision"))
        rejected(foreignEdit,"table_ref_invalid")
        val missing=query(token(saved))
        check(missing.getString("status")=="no_receipt" && !missing.has("receipt"))
        step("CT04","reconcile",JSONObject().put("confirmed",confirmed).put("replacement",missing))
        f.reset(t)
        val originalDirectory=read()
        val legacy=tables(originalDirectory).single()
        val originalRevision=originalDirectory.getString("revision")
        val change=JSONObject().put("action","table.cell.replace").put("revision",originalRevision)
            .put("tableRef",legacy.getString("tableRef")).put("cellRef",cells(legacy).getJSONArray(0).getJSONObject(1).getString("cellRef"))
            .put("old","小李").put("text","一次")
        val originalMarkup=f.body()
        val firstReceipt=JSONObject(f.modelCall(change).text)
        check(f.cards.save(f.id,originalMarkup))
        val restored=read()
        check(restored.getString("revision")!=originalRevision)
        check(JSONObject(f.modelCall(change).text).similar(firstReceipt) && f.body()==originalMarkup)
        val fresh=JSONObject(change.toString()).put("revision",restored.getString("revision"))
        val secondReceipt=JSONObject(f.modelCall(fresh).text)
        check(token(firstReceipt)!=token(secondReceipt) && Jsoup.parse(f.body()).selectFirst("tbody tr")!!.children().last()!!.text()=="一次")
        // Select only from the model-visible directory. Compare every body cell, including the other same-caption table.
        f.reset(t+t)
        val expected=mutableListOf("重复","小李","重复","","重复","小李","重复","")
        val durations=JSONArray()
        var wrongCells=0
        repeat(24) { trial ->
            val start=System.nanoTime()
            val d=read()
            val index=trial%8
            val tab=tables(d)[index/4]
            val row=(index%4)/2+1
            val col=index%2+1
            val entry=cells(tab).getJSONArray(row-1).getJSONObject(col-1)
            val value="case-$trial <王> & 李"
            val request=JSONObject().put("action","table.cell.replace").put("revision",d.getString("revision"))
                .put("tableRef",tab.getString("tableRef")).put("old",entry.getString("text")).put("text",value)
            when(trial/8) {
                0 -> request.put("cellRef",entry.getString("cellRef"))
                1 -> request.put("row",row).put("column",col)
                else -> request.put("row",row).put("column",tab.getJSONArray("columns").getString(col-1))
            }
            val result=f.modelCall(request)
            durations.put((System.nanoTime()-start)/1_000_000.0)
            check(result.status==ToolExecution.Status.SUCCEEDED) { result.text }
            expected[index]=value
            val stored=Jsoup.parse(f.body()).select("tbody td").map { it.text() }
            check(stored.size==expected.size)
            wrongCells+=expected.indices.count { stored[it]!=expected[it] }
        }
        step("CT01","directory-address-matrix",JSONObject().put("writes",durations.length())
            .put("wrongCells",wrongCells).put("readAndWriteMs",durations))
        return evidence
    }

    private class Fixture(root:File) {
        val cards=testCards(File(root,"library"))
        private val title="Allowed/Card"
        var id=cards.create(title,"initial").value
            private set
        fun replaceCard() {
            cards.delete(id)
            id=cards.create(title,"replacement").value
        }
        val media=listOf("image/png","audio/wav","video/mp4").mapIndexed { index,type ->
            cards.attach(id,"sample-$index."+listOf("png","wav","mp4")[index],type,byteArrayOf(1,2,3).inputStream())
        }
        var grant=WorkspaceGrant(card=setOf("read","edit","export","deliver"),cardNames=setOf(title))
        private val settings=AppSettings(agentDirectories=listOf(AgentDirectory(root.path, WorkspacePermission.WRITE,projectId="personal")))
        private val sources=CardSources(File(root,"mounts").apply { writeText(JSONObject().put("Allowed",root.path).toString()) })
        private val policy=WorkspaceCardPolicy(DesktopRuntime.company, "personal",root,{settings},sources,emptyList(), permissions = { grant })
        val catalog=WorkspaceTools({grant}) {}
        private val tool=CardTool(cards,CardFiles(DesktopRuntime.company, cards,File(root,"exports")),settings,sources=sources,prompts=com.mindtravel.reduction.plugin.skill.PromptPack,libraryRoot=root)
        private val registry:ToolRegistry
        init {
            reset("<p>public</p><a href='https://example.test'>link</a>")
            // These cases are about component edits the user asked for, not about protecting the user's blocks.
            ManagedCardOperations({ tool.cards },policy,tool.prompts,userAsked={ true }).register(catalog,{ tool },{UUID.randomUUID().toString()},{_,_->},{_,_->})
            registry=ToolRegistry(catalog.tools)
            // Serialize the actual model declaration too: Array fields must declare item types.
            check(catalog.tools.single().spec.toJson().toString().contains("components"))
        }
        private fun arguments(op: JSONObject) =
            JSONObject().put("summary", "检查卡片工具").put("card", id).put("do", op).toString()
        fun call(raw:JSONObject):ToolExecution {
            val op=JSONObject(raw.toString())
            val action=runCatching { CardAction.decode(op) }.getOrNull()
            if(action!=null && action.effect==CardEffect.EDIT && action != CardAction.CREATE && action != CardAction.CARD_RESTORE &&
                action != CardAction.UNDO && action != CardAction.GITHUB_ACTIVITY && action != CardAction.MOVE &&
                !op.has("revision") && !op.has("ref") && !op.has("at") && !op.has("move"))
                op.put("revision", cards.lifecycleRevision(id))
            return registry.executeWithOutcome("card",arguments(op))
        }
        fun declaration()=registry.specs().single { it.name=="card" }.toJson()
        fun operationProperties()=declaration().getJSONObject("function").getJSONObject("parameters")
            .getJSONObject("properties").getJSONObject("do").getJSONObject("properties")
        fun validate(op:JSONObject) = validateModelCalls(
            listOf(ToolCall(UUID.randomUUID().toString(), "card", arguments(op))), registry.specs(), ToolRequirement.AUTO)
        fun modelCall(op:JSONObject):ToolExecution { validate(op); return call(op) }
        fun entries():List<JSONObject> {
            val result=call(JSONObject().put("blocks",true))
            check(result.status==ToolExecution.Status.SUCCEEDED) { result.text }
            val rows=JSONObject(result.text).getJSONArray("blocks")
            return List(rows.length(),rows::getJSONObject)
        }
        fun ref(tag:String)=entries().single { it.getString("tag")==tag }.getString("ref")
        fun body()=requireNotNull(cards.document(id))
        fun reset(body:String) { check(cards.save(id,"<!doctype html><html><body>$body</body></html>")) }
    }
}
