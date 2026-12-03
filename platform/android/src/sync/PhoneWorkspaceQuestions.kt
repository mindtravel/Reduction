package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.runtime.api.io.installFrom
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Unacknowledged questions from a phone conversation, partitioned by the selected SSH profile. */
internal class PhoneWorkspaceQuestions(private val folder:File) {
    private fun peer(credential: String) = File(folder,BlobHash.of(credential.toByteArray(Charsets.US_ASCII)).value)

    @Synchronized fun save(credential:String,project:String,scope:String,turn:String,prompt:String,subjectContext:String="") {
        val dir=peer(credential)
        check(dir.isDirectory || dir.mkdirs()) { "无法保存待确认的问题" }
        // Speech trace IDs and typed turn IDs use different formats.
        val id=UUID.nameUUIDFromBytes(JSONArray(listOf(project,scope,turn)).toString().toByteArray(Charsets.UTF_8)).toString()
        val target=File(dir,"$id.json")
        val previous = if (target.isFile) JSONObject(target.readText()) else null
        val originalContext = previous?.takeIf { it.optString("question")==prompt }?.optString("subjectContext").orEmpty()
        val context = originalContext.ifBlank { subjectContext.take(1000) }
        val payload=JSONObject().put("protocol","workspace-question").put("project",project).put("scope",scope)
            .put("turn",id).put("question",prompt)
        if (context.isNotBlank()) payload.put("subjectContext",context)
        val tmp=File.createTempFile(".question-",".tmp",dir)
        try { tmp.writeText(payload.toString());target.installFrom(tmp) } finally { tmp.delete() }
    }

    fun deliver(credential:String,scopeFor:(String)->String,send:(JSONObject)->JSONObject?) {
        val files=peer(credential).listFiles { f -> f.isFile && f.extension=="json" } ?: return
        val scopes=mutableMapOf<String,String>()
        for(file in files){
            val saved = synchronized(this) { if (file.isFile) file.readText() else null } ?: continue
            val question=JSONObject(saved)
            val project=question.getString("project")
            if(scopes.getOrPut(project){scopeFor(project)}!=question.getString("scope"))continue
            val receipt=send(question) ?: return
            if(receipt.optString("protocol")=="workspace-question" && receipt.optString("received")==question.getString("turn")) {
                synchronized(this) {
                    if (file.isFile && file.readText()==saved) file.delete()
                }
            }
        }
    }
}
