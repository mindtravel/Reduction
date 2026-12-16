package com.mindtravel.reduction.plugin.standard.cards.format

import com.mindtravel.reduction.runtime.api.card.CARD_VERSION_CHANGED
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import java.util.UUID

class CardTableProblem(val code: String, message: String) : IllegalArgumentException(message)

internal fun isEditableCardTable(table: Element): Boolean =
    table.select("table, [rowspan], [colspan]").none { it !== table } &&
        table.sourceRange().authored && table.endSourceRange().authored &&
        bodyCardRows(table).all { row -> cardCells(row).all { it.sourceRange().authored } }

internal fun requireEditableCardTable(table: Element) {
    if (!isEditableCardTable(table)) throw CardTableProblem("table_structure_unsupported","此表含合并、嵌套或隐式边界，请读取 source 核对。")
}

internal class CardTableEdits(tables: List<Element>, private val revision: String, cardId:String) {
    private val scope = if (cardId.isEmpty()) "" else CardComponents.revision(cardId) + "/"
    private val tableKey = "data-card-table-ref"
    private val cellKey = "data-card-cell-ref"
    private val tableRefs = tables.mapIndexed { index, table ->
        table to table.attr(tableKey).ifEmpty { "t-$revision-${index + 1}" }
    }.toMap()
    private val counts = tableRefs.values.groupingBy { it }.eachCount()
    private val cellPrefixes = tableRefs.mapValues { (_,id) -> "c-${CardComponents.revision(id)}-$revision" }

    private fun fail(code: String, message: String): Nothing = throw CardTableProblem(code, message)
    private fun rows(table: Element) = bodyCardRows(table).map(::cardCells)
    private fun headers(table: Element): List<String> {
        val header = table.children().filter { it.normalName() == "thead" }.flatMap { it.children() }.singleOrNull()
        val cells=header?.let(::cardCells).orEmpty()
        return if(cells.any { it.hasAttr("colspan") || it.hasAttr("rowspan") }) emptyList() else cells.map { it.text() }
    }

    private fun cellRef(table: Element, cell: Element, row: Int, column: Int) =
        cell.attr(cellKey).ifEmpty { "${cellPrefixes.getValue(table)}-$row-$column" }

    private fun plain(cell: Element) = cell.childNodes().all { it is TextNode } &&
        cell.sourceRange().authored && cell.endSourceRange().authored
    private fun current(cell: Element) = if (plain(cell)) cell.textNodes().joinToString("") { it.wholeText } else cell.text()

    fun describe(table: Element, out: JSONObject) {
        val ref = tableRefs.getValue(table)
        val grid = try { CardTableGrid(table) } catch (_: CardTableProblem) { null }
        val editable = grid != null && counts[ref] == 1
        val physical = grid?.rows ?: rows(table).mapIndexed { r,line -> line.mapIndexed { c,tag -> GridCell(tag,r+1,c+1,1,1) } }
        out.put("tableRef",scope+ref).put("refScope",if(table.hasAttr(tableKey)) "persistent" else "revision")
            .put("columns",JSONArray(headers(table))).put("tableEditable",editable)
            .put("rowCount",physical.size).put("columnCount",grid?.columns ?: 0)
        out.put("rows",JSONArray(physical.map { line -> JSONArray(line.map { cell ->
            JSONObject().put("row",cell.row).put("column",cell.column).put("rowSpan",cell.height).put("colSpan",cell.width)
                .put("cellRef",scope+cellRef(table,cell.tag,cell.row,cell.column)).put("text",current(cell.tag))
                .put("editable",editable && plain(cell.tag))
        }) }))
    }

    private data class Patch(val start: Int,val end: Int,val value: String)

    fun edit(source: String, op: JSONObject): JSONObject {
        if (op.opt("revision") != revision) fail("version_conflict",CARD_VERSION_CHANGED)
        val ref = op.cardString("tableRef")
        val table = tableRefs.entries.singleOrNull { scope+it.value == ref }?.key
            ?: fail("table_ref_invalid","表格引用不存在或重复，请重新读取 blocks。")
        val grid = CardTableGrid(table)
        val columns = headers(table)
        val cellsByRef = mutableMapOf<String,Element>()
        val positions = mutableMapOf<Element,String>()
        for (line in grid.rows) for (anchor in line) {
            val cell = anchor.tag
            val id = cellRef(table,cell,anchor.row,anchor.column)
            if (cellsByRef.put(scope+id,cell) != null) fail("cell_ref_ambiguous","表内引用重复，请核对 source。")
            positions[cell] = id
        }
        val patches = mutableListOf<Patch>()
        val updated = JSONArray()
        val selected = mutableSetOf<Element>()
        val replacedTags = mutableSetOf<Element>()
        val action = op.getString("action")
        val extra = JSONObject()
        val byTag = grid.rows.flatten().associateBy { it.tag }
        fun resolve(change:JSONObject, covered:Boolean):GridCell {
            if (change.has("cellRef")) {
                if (change.has("row") || change.has("column")) fail("invalid_arguments","勿混用坐标与 cellRef。")
                return cellsByRef[change.cardString("cellRef")]?.let(byTag::getValue) ?: fail("cell_ref_invalid","引用不属于此表。")
            }
            fun index(key:String):Int {
                val n=change.opt(key) as? Number ?: fail("invalid_arguments","需要正整数坐标。")
                if(n.toInt()<1 || n.toDouble()!=n.toInt().toDouble()) fail("invalid_arguments","需要正整数坐标。")
                return n.toInt()
            }
            val row=index("row")
            val col=if(change.opt("column") is String) {
                val matches=columns.indices.filter { columns[it]==change.getString("column") }
                if(matches.size!=1) fail("column_not_unique","请使用唯一表头或列号。")
                matches.single()+1
            } else index("column")
            val anchor=grid.at(row,col) ?: fail("cell_not_found","坐标没有对应的表体单元格。")
            if (!covered && (anchor.row!=row || anchor.column!=col))
                fail("cell_covered","该位置属于锚点 "+scope+positions.getValue(anchor.tag)+"（行 ${anchor.row}–${anchor.bottom}，列 ${anchor.column}–${anchor.right}）。")
            return anchor
        }
        val changes = when(action) {
            "table.cell.replace" -> listOf(op)
            "table.cells.replace" -> op.getJSONArray("changes").let { list ->
                if(list.length() !in 1..128) fail("invalid_arguments","changes 需要 1 至 128 项。")
                List(list.length(),list::getJSONObject)
            }
            else -> emptyList()
        }
        for (change in changes) {
            val cell = resolve(change,false).tag
            if (!selected.add(cell)) fail("duplicate_cell","同一批不能重复编辑一个单元格。")
            if (!plain(cell)) fail("cell_not_plain_text","该格含格式或组件，请读 source 核对，整批未写入。")
            if (current(cell) != change.cardString("old")) fail("old_mismatch","卡片或单元格在你读过之后被改了，重新读取后再改；不要用旧内容覆盖。原值与 old 不同，整批未写入。")
            val value = change.cardString("text")
            if ('\u0000' in value || '\r' in value) fail("invalid_cell_text","请使用可写入 HTML 的文字，换行用 LF。")
            val span = bounds(cell)
            // Preserve whitespace and every byte outside edited text and newly stamped attributes.
            val html = value.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
            patches += Patch(span.opening,span.closing,html)
            cell.text(value)
            updated.put(JSONObject().put("cellRef",scope+positions.getValue(cell)).put("text",value))
        }
        if (changes.isEmpty()) {
            val selection=op.getJSONObject("selection")
            val start=selection.getJSONObject("start")
            val end=selection.getJSONObject("end")
            if(start.has("cellRef") != end.has("cellRef")) fail("invalid_arguments","两个端点使用相同寻址方式。")
            val first=resolve(start,true)
            val last=resolve(end,true)
            fun coordinate(point:JSONObject,key:String,fallback:Int)=if(point.opt(key) is Number) point.getInt(key) else fallback
            val r1=coordinate(start,"row",first.row); val r2=coordinate(end,"row",last.row)
            val c1=coordinate(start,"column",first.column); val c2=coordinate(end,"column",last.column)
            val refs=start.has("cellRef")
            val top=minOf(r1,r2); val bottom=if(refs) maxOf(first.bottom,last.bottom) else maxOf(r1,r2)
            val left=minOf(c1,c2); val right=if(refs) maxOf(first.right,last.right) else maxOf(c1,c2)
            val affected=byTag.values.filter { it.row<=bottom && it.bottom>=top && it.column<=right && it.right>=left }
            fun range(t:Int,l:Int,b:Int,r:Int)=JSONObject().put("top",t).put("left",l).put("bottom",b).put("right",r)
            val area=(bottom-top+1L)*(right-left+1L)
            val partial=affected.any { it.row<top || it.column<left || it.bottom>bottom || it.right>right }
            extra.put("range",range(top,left,bottom,right))
            if(action=="table.range.describe") return extra.put("revision",revision).put("tableRef",ref)
                .put("partialMerge",partial).put("anchors",JSONArray(affected.map { scope+positions.getValue(it.tag) }))
            if(table.hasAttr("data-chart")) fail("invalid_chart_value","图表需要独立的数据格。")
            fun safe(tag:Element) {
                if(!plain(tag) || tag.attributes().any { it.key !in setOf(cellKey,"colspan","rowspan") })
                    fail("cell_not_plain_text","结构操作仅支持没有额外属性的纯文本格。")
            }
            fun html(cell:GridCell,h:Int,w:Int,value:String):String {
                fun escape(s:String)=s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
                val name=cell.tag.normalName()
                return buildString {
                    append("<$name $cellKey=\"").append(escape(positions.getValue(cell.tag)).replace("\"","&quot;")).append('"')
                    if(h>1) append(" rowspan=\"$h\"")
                    if(w>1) append(" colspan=\"$w\"")
                    append('>').append(escape(value)).append("</$name>")
                }
            }
            if(action=="table.merge") {
                if(partial) fail("merge_partial_overlap","选择仅覆盖了部分合并区域。")
                if(affected.size<2) fail("merge_conflict","至少选两个独立锚点。")
                if(affected.size>128 || area>4096 || right-left+1>1000 || bottom-top+1>65534) fail("range_invalid","合并最多 128 个锚点和 4096 个逻辑位置。")
                if(affected.sumOf { it.height.toLong()*it.width }!=area ||
                    grid.elements[top-1].parent() !== grid.elements[bottom-1].parent()) fail("range_invalid","范围存在空洞或跨越行组。")
                affected.forEach { safe(it.tag) }
                val anchor=grid.at(top,left)!!
                if(affected.any { it.tag.normalName()!=anchor.tag.normalName() }) fail("merge_conflict","不可混合 th 和 td。")
                val texts=affected.map { current(it.tag) }.filter(String::isNotEmpty)
                val value=if(op.has("text")) op.cardString("text") else if(texts.size<=1) texts.firstOrNull().orEmpty()
                    else fail("merge_text_conflict","多个非空格，请显式指定合并后的 text。")
                if ('\u0000' in value || '\r' in value) fail("invalid_cell_text","文本包含无效字符。")
                affected.forEach { cell ->
                    val span=bounds(cell.tag)
                    patches+=Patch(span.start,span.end,if(cell==anchor) html(cell,bottom-top+1,right-left+1,value) else "")
                    replacedTags.add(cell.tag)
                }
                updated.put(JSONObject().put("cellRef",scope+positions.getValue(anchor.tag)).put("text",value))
            } else if(action=="table.unmerge") {
                if(first!=last) fail("range_invalid","取消合并只接受一个合并单元格。")
                if(first.height==1 && first.width==1) fail("not_merged","当前格未合并。")
                if(first.height.toLong()*first.width>4096) fail("range_invalid","一次拆分最多生成 4096 格。")
                safe(first.tag)
                extra.put("range",range(first.row,first.column,first.bottom,first.right))
                val span=bounds(first.tag)
                patches+=Patch(span.start,span.end,html(first,1,1,current(first.tag)))
                replacedTags.add(first.tag)
                updated.put(JSONObject().put("cellRef",scope+positions.getValue(first.tag)).put("text",current(first.tag)))
                for(r in first.row..first.bottom) {
                    val insertion=if(r==first.row) span.end else grid.rows[r-1].firstOrNull { it.column>first.right }?.tag?.sourceRange()?.startPos()
                        ?: bounds(grid.elements[r-1]).closing
                    val tags=StringBuilder()
                    for(c in first.column..first.right) {
                        if(r==first.row && c==first.column) continue
                        val id="c-"+UUID.randomUUID()
                        tags.append(Element(first.tag.normalName()).attr(cellKey,id).outerHtml())
                        updated.put(JSONObject().put("row",r).put("column",c).put("cellRef",scope+id).put("text",""))
                    }
                    if(tags.isNotEmpty()) patches+=Patch(insertion,insertion,tags.toString())
                }
            } else fail("invalid_arguments","未知表格动作。")
        }
        if (table.hasAttr("data-chart")) try {
            setCardChart(table,table.attr("data-chart"))
        } catch (e: IllegalArgumentException) {
            fail("invalid_chart_value",e.message.orEmpty())
        }
        fun stamp(tag: Element, key: String, id: String) {
            if (!tag.hasAttr(key) || tag.attr(key).isEmpty()) {
                if (tag.hasAttr(key)) fail("invalid_table_identity","空身份属性无效，请核对 source。")
                val at = tag.sourceRange().endPos()-1
                if (at < 0 || source.getOrNull(at) != '>') fail("table_structure_unsupported","单元格源码边界无效。")
                patches += Patch(at,at," $key=\"$id\"")
            }
        }
        stamp(table,tableKey,tableRefs.getValue(table))
        for ((cell,id) in positions) if(cell !in replacedTags) stamp(cell,cellKey,id)
        val output=StringBuilder(source.length)
        var cursor=0
        for(patch in patches.sortedWith(compareBy<Patch> { it.start }.thenBy { it.end })) {
            check(patch.start>=cursor)
            output.append(source,cursor,patch.start).append(patch.value)
            cursor=patch.end
        }
        val result=output.append(source,cursor,source.length).toString()
        return extra.put("source",result).put("revision",CardComponents.revision(result))
            .put("tableRef",ref).put("cells",updated)
    }

    companion object {
        fun identifyNew(table: Element) {
            table.attr("data-card-table-ref","t-"+UUID.randomUUID())
            bodyCardRows(table).flatMap(::cardCells).forEach { it.attr("data-card-cell-ref","c-"+UUID.randomUUID()) }
        }
    }
}
