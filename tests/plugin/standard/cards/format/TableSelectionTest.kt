package com.mindtravel.reduction.plugin.standard.cards.format

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TableSelectionTest {
    private fun doc(rows:String)="<html><body><!--keep--><table><tbody>$rows</tbody></table></body></html>"
    private fun read(source:String)=CardComponents.apply(JSONObject().put("source",source))
    private fun table(source:String)=read(source).getJSONArray("blocks").getJSONObject(0)
    private fun change(source:String,action:String,fields:JSONObject):JSONObject {
        val op=JSONObject(fields.toString()).put("action",action).put("tableRef",table(source).getString("tableRef"))
            .put("revision",CardComponents.revision(source))
        return CardComponents.apply(JSONObject().put("source",source).put("change",op))
    }
    private fun point(r:Int,c:Int)=JSONObject().put("row",r).put("column",c)
    private fun range(r:Int,c:Int,rr:Int,cc:Int)=JSONObject().put("selection",JSONObject().put("start",point(r,c)).put("end",point(rr,cc)))
    @Test fun conflictsNeverSilentlyExpandOrReplaceAnotherCell() {
        val source=doc("<tr><td rowspan='2'>A</td><td>B</td></tr><tr><td>C</td></tr>")
        fun refused(code:String,action:String,args:JSONObject) {
            assertEquals(code,assertThrows(CardTableProblem::class.java){change(source,action,args)}.code)
        }
        refused("merge_partial_overlap","table.merge",range(2,1,2,2))
        refused("merge_text_conflict","table.merge",range(1,1,2,2))
        refused("cell_covered","table.cell.replace",point(2,1).put("old","A").put("text","bad"))
        val next=change(source,"table.merge",range(2,2,1,1).put("text","  <A&>  ")).getString("source")
        assertTrue(next.contains("<!--keep-->"))
        val cell=table(next).getJSONArray("rows").getJSONArray(0).getJSONObject(0)
        assertEquals("  <A&>  ",cell.getString("text"))
        val split=change(next,"table.unmerge",range(2,2,2,2))
        assertEquals(4,split.getJSONArray("cells").length())
        assertEquals(cell.getString("cellRef"),table(split.getString("source")).getJSONArray("rows").getJSONArray(0).getJSONObject(0).getString("cellRef"))
    }

    @Test fun largeSpanDirectoryScalesWithAuthoredCells() {
        val normal=doc("<tr><td>a</td><td>b</td></tr>".repeat(400))
        val mixed=doc("<tr><td rowspan='2'>a</td><td>b</td></tr><tr><td>c</td></tr>".repeat(200))
        val wide=doc("<tr><td rowspan='400' colspan='1000'>a</td></tr>"+"<tr></tr>".repeat(399))
        for((label,source,count) in listOf(Triple("normal",normal,800),Triple("mixed",mixed,600),Triple("wide",wide,1))) {
            val start=System.nanoTime()
            val directory=table(source)
            val json=directory.toString().toByteArray()
            val ms=(System.nanoTime()-start)/1_000_000
            val rows=directory.getJSONArray("rows")
            assertEquals(count,(0 until rows.length()).sumOf { rows.getJSONArray(it).length() })
            if(label=="wide") { assertEquals(1000,directory.getInt("columnCount"));assertTrue(json.size<5000) }
            assertTrue("Directory took $ms ms",ms<3000)
            val writes=List(7) {
                val op=point(1,1).put("action","table.cell.replace").put("revision",CardComponents.revision(source))
                    .put("tableRef",directory.getString("tableRef")).put("old","a").put("text","verified")
                val begin=System.nanoTime()
                val result=CardComponents.apply(JSONObject().put("source",source).put("change",op))
                val duration=(System.nanoTime()-begin)/1_000_000
                assertEquals("verified",table(result.getString("source")).getJSONArray("rows").getJSONArray(0).getJSONObject(0).getString("text"))
                duration
            }.sorted()
            assertTrue("Write exceeded 3 s",writes.last()<3000)
            println("CARD directory $label anchors=$count bytes=${json.size} ms=$ms writeP95Ms=${writes.last()}")
        }
    }
}
