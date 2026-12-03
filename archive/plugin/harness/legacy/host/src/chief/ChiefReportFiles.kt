package com.mindtravel.reduction.plugin.harness.legacy.host.chief

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import org.json.JSONArray
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Replace the workspace index only after all documents it references exist. SQLite owns the revisions. */
internal class ChiefReportFiles(private val directory:File,private val tickets:ChiefTickets, private val backlog:(String,String)->List<org.json.JSONObject>) {
    @Synchronized fun refresh(project:String,root:String) {
        val key=MessageDigest.getInstance("SHA-256").digest(JSONArray(listOf(project,root)).toString().toByteArray())
            .joinToString("") { "%02x".format(it) }
        val folder=File(directory,key).toPath()
        Files.createDirectories(folder)
        val index=buildString {
            append("# ").appendLine(project).appendLine()
            val orders=backlog(project,root)
            if(orders.isNotEmpty()){
                appendLine("## 工作区工单").appendLine()
                for(order in orders)append("- ").append(order.getString("title")).append(" · ").appendLine(order.getString("status"))
                appendLine()
            }
            for(row in tickets.reportIndex(project,root)){
                val (ticket,goal,status,phase,revision)=row
                val heading=goal.lineSequence().firstOrNull().orEmpty().replace("\n"," ").take(160)
                append("## ").appendLine(heading).appendLine()
                appendLine(phase.ifBlank { status }).appendLine()
                if(revision.isNotEmpty()){
                    val filename="$revision.md"
                    val document=folder.resolve(filename)
                    if(!Files.isRegularFile(document))write(document,tickets.reportText(project,root,ticket,revision))
                    appendLine(row.summary).appendLine().appendLine("[完整汇报]($filename)").appendLine()
                }
            }
        }
        val path=folder.resolve("workspace.md")
        if(!Files.isRegularFile(path) || Files.readString(path)!=index)write(path,index)
    }

    private fun write(target:java.nio.file.Path,content:String){
        val tmp=Files.createTempFile(target.parent,".report-",".tmp")
        try {
            Files.writeString(tmp,content)
            Files.move(tmp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp) }
    }
}
