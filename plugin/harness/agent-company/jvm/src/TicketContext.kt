package com.mindtravel.reduction.desktop

import org.json.JSONArray
import org.json.JSONObject

/** A projection for one model role. Only resources placed in this instance can be paged. */
internal class TicketContext(private val previewSize:Int, private val sourcePages: WorkspaceSourcePages? = null) {
    companion object {
        fun pageRequest(reply: String): JSONObject? =
            runCatching { JSONObject(reply.removePrefix("```json").removeSuffix("```").trim()) }.getOrNull()
                ?.takeIf { it.has("_read") || it.has("_reads") }
    }
    val projectSource: JSONObject? get() = sourcePages?.rootReference()
    private val resources = linkedMapOf<String,String>()
    private class FrozenText(val value: String, val expected: String?) {
        val digest: String by lazy {
            StaffDeliveries.digest(value.toByteArray(Charsets.UTF_8)).also {
                check(expected == null || expected == it) { "随单资料摘要不匹配" }
            }
        }
    }
    private val frozenWorkspace = mutableMapOf<String,FrozenText>()
    private val citedReports = mutableMapOf<String,String>()
    private val deferred=linkedMapOf<String,()->String>()
    fun register(id:String,reader:()->String) { deferred[id]=reader }
    private data class Ranged(val size:Int,val read:(Int,Int)->String)
    private val ranged=linkedMapOf<String,Ranged>()

    fun registerRange(id:String,size:Int,reader:(Int,Int)->String):Any {
        if(size==0)return ""
        ranged[id]=Ranged(size,reader)
        return JSONObject().put("ref",id).put("chars",size)
    }

    private class Coverage {
        var next=0
        private val later=java.util.TreeMap<Int,Int>()
        fun include(start:Int,end:Int){
            if(start>next)later.merge(start,end,::maxOf) else next=maxOf(next,end)
            while(later.isNotEmpty() && later.firstKey()<=next)next=maxOf(next,later.pollFirstEntry().value)
        }
    }

    fun text(id:String,value:String): Any {
        if(value.length <= previewSize) return value
        resources[id]=value
        return JSONObject().put("ref",id).put("chars",value.length).put("preview",value.take(previewSize))
    }
    /** This node received the exact value. Keep the read tool separate from personal-material and
     * other role-only projections, which also use text() for model paging. */
    fun workspaceText(ref: String, value: String, sha256: String? = null): Any {
        frozenWorkspace[ref] = FrozenText(value,sha256)
        return text(ref,value)
    }

    fun citeWorkspaceReport(ticket: String, revision: String): String {
        val canonical = "workspace/report/$ticket/$revision"
        require(canonical in deferred) { "汇报引用尚未登记" }
        val alias = "order/$ticket/report"
        citedReports[alias] = canonical
        return alias
    }

    fun files(sources:JSONArray) = JSONArray((0 until sources.length()).map { index ->
        val file=sources.getJSONObject(index)
        val ref = "file/$index"
        val digest = file.getString("sha256")
        val textDigest = file.optString("textSha256", digest)
        JSONObject().put("path",file.getString("path")).put("sha256",digest).put("ref",ref)
            .put("text",workspaceText(ref,file.getString("text"),textDigest))
            .apply {
                if (textDigest != digest) put("textSha256", textDigest)
                if (file.has("reportProject")) put("sourceWorkspace",file.getString("reportProject")).put("kind","publishedReport")
            }
    })
    val canRead: Boolean get() = resources.isNotEmpty() || deferred.isNotEmpty() || ranged.isNotEmpty()

    fun workspacePage(ref: String, offset: Int): JSONObject {
        if (WorkspaceSourcePages.handles(ref)) {
            return requireNotNull(sourcePages) { "本轮没有项目源码读取入口" }.page(ref,offset)
        }
        val canonical = citedReports[ref] ?: ref
        val frozen = frozenWorkspace[ref]
        val full = frozen?.value ?: if (canonical.startsWith("workspace/")) resources[canonical] ?: deferred[canonical]?.invoke() else null
        require(full != null) { "该引用未在本节点登记。随单文件请用 files[].ref，历史汇报请用 citedReports[].ref 或 workspace/index 返回的 ref。" }
        require(offset in 0..full.length) { "超出资料范围，请从 0 或上一页的 nextOffset 续读（共 ${full.length} 字符）" }
        val start = if (offset in 1 until full.length && full[offset].isLowSurrogate()) offset-1 else offset
        var end = minOf(start.toLong()+4000, full.length.toLong()).toInt()
        if (end in 1 until full.length && full[end].isLowSurrogate()) end++
        return JSONObject().put("ref",canonical).put("offset",start).put("chars",full.length).put("text",full.substring(start,end)).apply {
            if (frozen != null) put("kind","frozen").put("sha256",frozen.digest)
            else if (canonical.startsWith("workspace/report/")) {
                val digest = StaffDeliveries.digest(full.toByteArray(Charsets.UTF_8))
                check(canonical.substringAfterLast('/') == digest) { "汇报版本摘要不匹配" }
                put("kind","frozen").put("sha256",digest)
            }
            if(end < full.length) put("nextOffset",end)
        }
    }

    fun complete(input:JSONObject, structuredRead:Boolean = false, ask:(JSONObject)->String):String {
        if(!canRead) return ask(input)
        val prompt=JSONObject(input.toString())
        if (!structuredRead) prompt.put("readProtocol",com.mindtravel.reduction.harness.prompts.PromptPack.resource("workflow/read").body)
        val pages=JSONArray()
        val sizes=resources.mapValues { it.value.length }.toMutableMap()
        for((id,source) in ranged)sizes[id]=source.size
        val seen=mutableMapOf<String,Coverage>()
        var remaining=sizes.values.sumOf { (it.toLong()+3999)/4000 }*2+4
        var retained=0
        while(true) {
            val index=JSONArray(sizes.map { (id,size) ->
                val next=seen[id]?.next ?: 0
                JSONObject().put("ref",id).put("nextUnread",if(next<size)next else JSONObject.NULL)
            })
            prompt.put("pages",pages).put("readState",index).put("remainingReads",remaining)
            val reply=ask(prompt)
            val read=pageRequest(reply)
            val requests = when {
                structuredRead && read?.has("_reads") == true -> read.getJSONArray("_reads").objects()
                read?.has("_read") == true -> listOf(read)
                else -> return reply
            }
            check(remaining > 0) { "本轮读取次数已用完" }
            prompt.remove("readError")
            for (part in requests) {
                if (remaining == 0L) break
                val id=part.getString("_read")
                val source=ranged[id]
                val full=resources[id] ?: deferred[id]?.invoke()
                val size = source?.size ?: full?.length
                if (size == null) {
                    require(remaining-- > 0) { "本轮读取次数已用完，原工单可继续" }
                    prompt.put("readError", JSONObject().put("code","unknown_ref").put("ref",id.take(300))
                        .put("message","请从当前输入或工作区目录选择有效引用"))
                    continue
                }
                if(sizes.putIfAbsent(id,size)==null)remaining+=2*((size.toLong()+3999)/4000)
                require(remaining-- > 0) { "本轮读取次数已用完，原工单可继续" }
                val requested=part.getInt("offset")
                if (requested !in 0..size) {
                    prompt.put("readError", JSONObject().put("code","offset_out_of_range").put("ref",id).put("chars",size))
                    continue
                }
                if (requested == size) {
                    if (pages.objects().none { it.getString("ref") == id && it.getInt("offset") == size })
                        pages.put(JSONObject().put("ref",id).put("offset",size).put("text","").put("nextOffset",JSONObject.NULL))
                    continue
                }
                val from=maxOf(0,requested-1)
                val to=minOf(size.toLong(),requested.toLong()+4001).toInt()
                val window=source?.read?.invoke(from,to) ?: requireNotNull(full).substring(from,to)
                check(window.length==to-from) { "资料快照读取不完整" }
                fun middle(i:Int)=i in 1 until size && window[i-from].isLowSurrogate() && window[i-from-1].isHighSurrogate()
                val offset=if(middle(requested))requested-1 else requested
                var end=minOf(size.toLong(),offset.toLong()+4000).toInt()
                if(middle(end))end++
                seen.getOrPut(id,::Coverage).include(offset,end)
                if(part.has("notes"))prompt.put("notes",part.getString("notes").take(3000))
                for(i in pages.length()-1 downTo 0) {
                    val old=pages.getJSONObject(i)
                    if(old.getString("ref")==id && old.getInt("offset")==offset) {
                        retained-=old.getString("text").length
                        pages.remove(i)
                    }
                }
                while(pages.length()>0 && retained+end-offset>16000){
                    retained-=pages.getJSONObject(0).getString("text").length
                    pages.remove(0)
                }
                retained+=end-offset
                pages.put(JSONObject().put("ref",id).put("offset",offset).put("text",window.substring(offset-from,end-from))
                    .put("nextOffset",if(end<size) end else JSONObject.NULL))
            }
        }
    }
}
