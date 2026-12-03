package com.mindtravel.reduction.plugin.harness.legacy.host.workspace

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages
import com.mindtravel.reduction.runtime.workspace.objects


import org.json.JSONArray
import org.json.JSONObject

/** A projection for one model role. Only resources placed in this instance can be paged. */
class TicketContext(private val previewSize:Int, private val sourcePages: WorkspaceSourcePages?, private val readProtocol: () -> String) {
    companion object {
        fun pageRequest(reply: String): JSONObject? =
            runCatching { JSONObject(reply.removePrefix("```json").removeSuffix("```").trim()) }.getOrNull()
                ?.takeIf { it.has("_read") || it.has("_reads") }
    }
    val projectSource: JSONObject? get() = sourcePages?.rootReference()
    /** A manifest is not document text; the Agent reads the original through its Shell. */
    fun attachments(files: JSONArray) = JSONArray(files.objects().map { file ->
        val identity = TaskOriginals.attachmentIdentity(file)
        val path = TaskOriginals.attachmentPath(file.getString("messageId"),identity)
        require(file.getString("path") == path) { "随单附件路径无效" }
        identity.toJson().put("path","/input/$path").put("bytes",file.getLong("originalSize"))
            .put("readWith","shell").put("contentRead",false)
    })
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

    /** Material state only. The caller's Harness owns inference and call-ID receipts. */
    fun reading(input: JSONObject, structuredRead: Boolean = false) = Reading(input, structuredRead)

    inner class Reading internal constructor(input: JSONObject, structuredRead: Boolean) {
        private val context = JSONObject(input.toString()).apply {
            if (this@TicketContext.canRead && !structuredRead)
                put("readProtocol", readProtocol())
        }
        private val pages = JSONArray()
        private val sizes = resources.mapValues { it.value.length }.toMutableMap().apply {
            for ((id, source) in ranged) put(id, source.size)
        }
        private val seen = mutableMapOf<String, Coverage>()
        private var retained = 0
        val canRead: Boolean get() = this@TicketContext.canRead

        private fun index() = JSONArray(sizes.map { (id, size) ->
            val next = seen[id]?.next ?: 0
            JSONObject().put("ref", id).put("nextUnread", if (next < size) next else JSONObject.NULL)
        })

        fun prompt(): JSONObject = JSONObject(context.toString()).apply {
            if (this@TicketContext.canRead)
                put("pages", JSONArray(pages.toString())).put("readState", index())
        }

        fun beginBatch() { context.remove("readError") }

        /** Return the actual page or actual failure of exactly this requested read. */
        fun read(part: JSONObject): JSONObject {
            val id = part.getString("_read")
            fun result(status: String) = JSONObject().put("status", status).put("readState", index())
                .apply { if (context.has("notes")) put("notes", context.getString("notes")) }
            fun failure(code: String, message: String, size: Int? = null): JSONObject {
                val error = JSONObject().put("code", code).put("ref", id.take(300)).put("message", message.take(300))
                    .apply { if (size != null) put("chars", size) }
                context.put("readError", error)
                return result("error").put("readError", error)
            }
            if (!canRead) return failure("read_unavailable", "当前任务没有可读资料")
            try {
                val source = ranged[id]
                val full = resources[id] ?: deferred[id]?.invoke()
                val size = source?.size ?: full?.length
                    ?: return failure("unknown_ref", "请从当前输入或工作区目录选择有效引用")
                sizes.putIfAbsent(id, size)
                val requested = part.get("offset")
                if (requested !is Int) return failure("invalid_offset", "字符起点超出整数范围")
                if (requested !in 0..size) return failure("offset_out_of_range", "超出资料范围", size)
                val page = if (requested == size) {
                    JSONObject().put("ref", id).put("offset", size).put("text", "").put("nextOffset", JSONObject.NULL)
                } else {
                    val from = maxOf(0, requested - 1)
                    val to = minOf(size.toLong(), requested.toLong() + 4001).toInt()
                    val window = source?.read?.invoke(from, to) ?: requireNotNull(full).substring(from, to)
                    check(window.length == to - from) { "资料快照读取不完整" }
                    fun middle(i: Int) = i in 1 until size && window[i - from].isLowSurrogate() && window[i - from - 1].isHighSurrogate()
                    val offset = if (middle(requested)) requested - 1 else requested
                    var end = minOf(size.toLong(), offset.toLong() + 4000).toInt()
                    if (middle(end)) end++
                    seen.getOrPut(id, ::Coverage).include(offset, end)
                    if (part.has("notes")) context.put("notes", part.getString("notes").take(3000))
                    JSONObject().put("ref", id).put("offset", offset).put("text", window.substring(offset - from, end - from))
                        .put("nextOffset", if (end < size) end else JSONObject.NULL)
                }
                for (i in pages.length() - 1 downTo 0) {
                    val old = pages.getJSONObject(i)
                    if (old.getString("ref") == id && old.getInt("offset") == page.getInt("offset")) {
                        retained -= old.getString("text").length
                        pages.remove(i)
                    }
                }
                val length = page.getString("text").length
                while (pages.length() > 0 && retained + length > 16000) {
                    retained -= pages.getJSONObject(0).getString("text").length
                    pages.remove(0)
                }
                retained += length
                pages.put(page)
                return result("ok").put("page", JSONObject(page.toString()))
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (e: Exception) {
                return failure("read_failed", e.message ?: "资料读取失败")
            }
        }
    }

    /** Legacy textual paging for Staff; structured Chief calls use Reading as a tool port. */
    fun complete(input: JSONObject, structuredRead: Boolean = false, ask: (JSONObject) -> String): String {
        if (!canRead) return ask(input)
        val reading = reading(input, structuredRead)
        while (true) {
            val reply = ask(reading.prompt())
            val read = pageRequest(reply)
            val requests = when {
                structuredRead && read?.has("_reads") == true -> read.getJSONArray("_reads").objects()
                read?.has("_read") == true -> listOf(read)
                else -> return reply
            }
            check(reading.canRead) { "当前任务没有可读资料" }
            reading.beginBatch()
            for (part in requests) {
                if (!reading.canRead) break
                reading.read(part)
            }
        }
    }
}
