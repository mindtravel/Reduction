package com.mindtravel.reduction.plugin.standard.cards.format

import org.jsoup.nodes.Element
import java.util.PriorityQueue
import java.util.TreeMap

internal data class GridCell(val tag: Element, val row: Int, val column: Int, val height: Int, val width: Int) {
    val bottom = row + height - 1
    val right = column + width - 1
    fun contains(r:Int,c:Int) = r in row..bottom && c in column..right
}

/** Only authored cells are retained. Active column intervals expire once, even for a huge rowspan. */
internal class CardTableGrid(table: Element) {
    val elements = bodyCardRows(table)
    val rows = ArrayList<List<GridCell>>(elements.size)
    private val spanning = mutableListOf<GridCell>()
    var columns = 0
        private set
    init {
        fun invalid(): Nothing = throw CardTableProblem("table_structure_unsupported","表格跨度重叠、越界或源码边界不明确。")
        fun span(cell:Element,key:String,max:Int):Int {
            if (!cell.hasAttr(key)) return 1
            return cell.attr(key).toIntOrNull()?.takeIf { it in 1..max } ?: invalid()
        }
        if (!table.sourceRange().authored || !table.endSourceRange().authored ||
            table.select("table").any { it !== table }) invalid()
        val occupied = TreeMap<Int,GridCell>()
        val expire = PriorityQueue(compareBy<GridCell> { it.bottom })
        for ((index,rowTag) in elements.withIndex()) {
            val row=index+1
            while (expire.isNotEmpty() && expire.peek().bottom < row) occupied.remove(expire.remove().column)
            var col=1
            rows += cardCells(rowTag).map { tag ->
                if (!tag.sourceRange().authored) invalid()
                while (true) { val previous=occupied.floorEntry(col)?.value ?: break
                    if (previous.right < col) break
                    col=previous.right+1
                }
                val cell=GridCell(tag,row,col,span(tag,"rowspan",65534),span(tag,"colspan",1000))
                if (cell.bottom > elements.size || elements[cell.bottom-1].parent() !== rowTag.parent() ||
                    (occupied.ceilingKey(col) ?: Int.MAX_VALUE) <= cell.right || cell.right > 65535) invalid()
                if (cell.height>1) { occupied[col]=cell; expire.add(cell); spanning.add(cell) }
                col=cell.right+1
                columns=maxOf(columns,cell.right)
                cell
            }
        }
    }
    fun at(row:Int,column:Int):GridCell? {
        val line=rows.getOrNull(row-1) ?: return null
        val index=line.binarySearchBy(column) { it.column }
        if(index>=0) return line[index]
        return line.getOrNull(-index-2)?.takeIf { it.right>=column } ?: spanning.firstOrNull { it.contains(row,column) }
    }
}
