package com.mindtravel.reduction.card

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
        return header?.let(::cardCells)?.map { it.text() }.orEmpty()
    }

    private fun cellRef(table: Element, cell: Element, row: Int, column: Int) =
        cell.attr(cellKey).ifEmpty { "${cellPrefixes.getValue(table)}-$row-$column" }

    private fun plain(cell: Element) = cell.childNodes().all { it is TextNode } &&
        cell.sourceRange().authored && cell.endSourceRange().authored
    private fun current(cell: Element) = if (plain(cell)) cell.textNodes().joinToString("") { it.wholeText } else cell.text()

    fun describe(table: Element, out: JSONObject) {
        val ref = tableRefs.getValue(table)
        val editable = isEditableCardTable(table) && counts[ref] == 1
        out.put("tableRef",scope+ref).put("refScope",if(table.hasAttr(tableKey)) "persistent" else "revision")
            .put("columns",JSONArray(headers(table))).put("tableEditable",editable)
        out.put("rows",JSONArray(rows(table).mapIndexed { r, cells ->
            JSONArray(cells.mapIndexed { c, cell -> JSONObject().put("row",r+1).put("column",c+1)
                .put("cellRef",scope+cellRef(table,cell,r+1,c+1)).put("text",current(cell)).put("editable",editable && plain(cell)) })
        }))
    }

    private data class Patch(val start: Int,val end: Int,val value: String)

    fun edit(source: String, op: JSONObject): JSONObject {
        if (op.opt("revision") != revision) fail("version_conflict","表格版本已变化，请读 blocks 并核对原值。")
        val ref = op.cardString("tableRef")
        val table = tableRefs.entries.singleOrNull { scope+it.value == ref }?.key
            ?: fail("table_ref_invalid","表格引用不存在或重复，请重新读取 blocks。")
        requireEditableCardTable(table)
        val body = rows(table)
        val columns = headers(table)
        val cellsByRef = mutableMapOf<String,Element>()
        val positions = mutableMapOf<Element,String>()
        for ((r,cells) in body.withIndex()) for ((c,cell) in cells.withIndex()) {
            val id = cellRef(table,cell,r+1,c+1)
            if (cellsByRef.put(scope+id,cell) != null) fail("cell_ref_ambiguous","表内引用重复，请核对 source。")
            positions[cell] = id
        }
        val changes = if (op.getString("action") == "table.cell.replace") listOf(op) else {
            val list = op.getJSONArray("changes")
            if (list.length() !in 1..128) fail("invalid_arguments","changes 需要 1 至 128 个单元格。")
            List(list.length(),list::getJSONObject)
        }
        val patches = mutableListOf<Patch>()
        val selected = mutableSetOf<Element>()
        val updated = JSONArray()
        for (change in changes) {
            val cell = if (change.has("cellRef")) {
                if (change.has("row") || change.has("column")) fail("invalid_arguments","cellRef 与行列坐标只能选一种。")
                cellsByRef[change.cardString("cellRef")] ?: fail("cell_ref_invalid","cellRef 不属于当前表，请读取 blocks。")
            } else {
                fun number(key: String): Int = change.get(key).let { value ->
                    if (value !is Number || value.toDouble() != value.toInt().toDouble() || value.toInt() < 1)
                        fail("invalid_arguments","行列编号必须是从 1 开始的整数。")
                    value.toInt()
                }
                val col = if (change.opt("column") is String) {
                    val matches = columns.indices.filter { columns[it] == change.getString("column") }
                    if (matches.size != 1) fail("column_not_unique","表头缺失或重名，请改用 cellRef 或列号。")
                    matches.single()+1
                } else number("column")
                body.getOrNull(number("row")-1)?.getOrNull(col-1) ?: fail("cell_not_found","行列超出表体，请读取 blocks。")
            }
            if (!selected.add(cell)) fail("duplicate_cell","同一批不能重复编辑一个单元格。")
            if (!plain(cell)) fail("cell_not_plain_text","该格含格式或组件，请读 source 核对，整批未写入。")
            if (current(cell) != change.cardString("old")) fail("old_mismatch","单元格当前文字与 old 不同，请读 blocks 核对，整批未写入。")
            val value = change.cardString("text")
            if ('\u0000' in value || '\r' in value) fail("invalid_cell_text","请使用可写入 HTML 的文字，换行用 LF。")
            val span = bounds(cell)
            // Preserve whitespace and every byte outside edited text and newly stamped attributes.
            val html = value.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
            patches += Patch(span.opening,span.closing,html)
            cell.text(value)
            updated.put(JSONObject().put("cellRef",scope+positions.getValue(cell)).put("text",value))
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
        for ((cell,id) in positions) stamp(cell,cellKey,id)
        val output = StringBuilder(source)
        for (patch in patches.sortedByDescending { it.start }) output.replace(patch.start,patch.end,patch.value)
        val result = output.toString()
        return JSONObject().put("source",result).put("revision",CardComponents.revision(result))
            .put("tableRef",ref).put("cells",updated)
    }

    companion object {
        fun identifyNew(table: Element) {
            table.attr("data-card-table-ref","t-"+UUID.randomUUID())
            bodyCardRows(table).flatMap(::cardCells).forEach { it.attr("data-card-cell-ref","c-"+UUID.randomUUID()) }
        }
    }
}
