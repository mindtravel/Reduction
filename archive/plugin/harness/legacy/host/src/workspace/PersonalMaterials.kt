package com.mindtravel.reduction.plugin.harness.legacy.host.workspace

import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardOrganization
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.api.card.CardWriteTarget

import com.mindtravel.reduction.runtime.api.workflow.SessionMaterialSource
import com.mindtravel.reduction.plugin.harness.shared.FrozenCards
import com.mindtravel.reduction.plugin.harness.shared.SelectedPersonalCards
import com.mindtravel.reduction.runtime.api.materials.CardId
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.workflow.MemoMaterialSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.io.Writer
import java.nio.file.Files
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class MaterialKind(val wire: String) {
    CARD("card"), MEMO("memo"), SESSION("session"), REPLAY("replay");

    companion object {
        fun fromWire(value: String): MaterialKind =
            entries.firstOrNull { it.wire == value } ?: throw IllegalArgumentException("未知资料类型")
    }
}

internal data class SelectedMaterial(val kind: MaterialKind, val key: String) {
    fun json()=JSONObject().put("kind",kind.wire).put("key",key)
    companion object {
        fun parse(list:JSONArray):List<SelectedMaterial> {
            require(list.length()<=16) { "一张工单最多引用 16 份应用资料" }
            return (0 until list.length()).map { index ->
                val item=list.getJSONObject(index)
                val kind=MaterialKind.fromWire(item.getString("kind"))
                val key=item.getString("key")
                require(key.isNotBlank() && key.length<=256)
                if(kind==MaterialKind.SESSION || kind==MaterialKind.REPLAY)require(key!="*" && key.matches(Regex("[A-Za-z0-9._-]{1,120}"))) { "请选择一段具体会话" }
                SelectedMaterial(kind,key)
            }.distinct().sortedWith(compareBy({ it.kind.wire }, SelectedMaterial::key))
        }
    }
}

/** Selected originals are immutable user data. UTF-16BE permits exact character-range reads on disk. */
class PersonalMaterials(private val directory:File,private val cards:SelectedPersonalCards,
                                 private val log:SessionMaterialSource,private val replays:File,private val memos:MemoMaterialSource,
                                 private val cardWriteScope: () -> String) {
    private val clock=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
    private fun hex(bytes:ByteArray)=bytes.joinToString("") { "%02x".format(it) }
    private fun folder(project:String,root:String)=File(directory,hex(MessageDigest.getInstance("SHA-256")
        .digest(JSONArray(listOf(project,root)).toString().toByteArray())))
    fun options(kind:String,query:String,offset:Int):JSONObject {
        val items = when (MaterialKind.fromWire(kind)) {
            MaterialKind.CARD -> cards.options().map { JSONObject().put("key",it.id.value).put("title",it.path) }
            MaterialKind.MEMO -> memos.materialOptions().map { memo ->
                JSONObject().put("key",memo.key).put("title",memo.title)
            }
            MaterialKind.SESSION -> {
                val sessions = JSONObject(log.sessions()).getJSONArray("sessions")
                (0 until sessions.length()).map { index ->
                    val row = sessions.getJSONObject(index)
                    val at = clock.format(Instant.ofEpochMilli(row.getLong("first")))
                    JSONObject().put("key",row.getString("id")).put("title","$at · ${row.getInt("count")} 条日志")
                }
            }
            MaterialKind.REPLAY -> replayFiles().groupBy { it.session }.map { (session, turns) ->
                val at = clock.format(Instant.ofEpochMilli(turns.first().started))
                JSONObject().put("key",session).put("title","$at · ${turns.size} 段回放")
            }
        }
        val matches=items.filter { it.getString("title").contains(query.trim(),true) }
        val start=offset.coerceIn(0,matches.size)
        return JSONObject().put("items",JSONArray(matches.drop(start).take(40))).put("total",matches.size).put("offset",start)
    }

    internal fun capture(project:String,root:String,selection:List<SelectedMaterial>):JSONArray {
        val base=folder(project,root).toPath()
        Files.createDirectories(base)
        return JSONArray(selection.map { selected ->
            val writeScope = if (selected.kind == MaterialKind.CARD) cardWriteScope() else null
            val selectedCard = if (selected.kind == MaterialKind.CARD)
                cards.freeze(CardId(selected.key), FrozenCards(base.resolve("cards").toFile())) else null
            check(writeScope == null || writeScope == cardWriteScope()) { "卡库已切换，请重新选择资料" }
            val tmp=Files.createTempFile(base,".snapshot-",".tmp")
            try {
                val digest=MessageDigest.getInstance("SHA-256")
                val label=DigestOutputStream(Files.newOutputStream(tmp),digest).bufferedWriter(Charsets.UTF_16BE).use { out ->
                    when(selected.kind){
                        MaterialKind.CARD -> {
                            val card = checkNotNull(selectedCard).first
                            out.write(card.document)
                            listOf(card.folder, card.title).filter(String::isNotEmpty).joinToString("/")
                        }
                        MaterialKind.MEMO -> {
                            val memo = memos.snapshot(selected.key) ?: error("所选待办已不存在")
                            out.write(memo.toString())
                            memo.getString("text").take(80)
                        }
                        MaterialKind.SESSION -> {
                            val count=log.copySession(selected.key) { out.appendLine(it) }
                            require(count>0) { "所选会话没有保存的日志" }
                            "会话日志"
                        }
                        MaterialKind.REPLAY -> {
                            require(copyReplay(selected.key,out)>0) { "所选会话没有模型回放" }
                            "模型请求与回放"
                        }
                    }
                }
                val bytes=Files.size(tmp)
                require(bytes/2<=Int.MAX_VALUE) { "此份资料超过可寻址范围" }
                val hash=hex(digest.digest())
                val target=base.resolve("$hash.txt")
                try { Files.move(tmp,target) } catch(_:java.nio.file.FileAlreadyExistsException) { }
                selected.json().put("title",label).put("sha256",hash).put("chars",(bytes/2).toInt()).apply {
                    if(selectedCard != null) {
                        put("editable", true)
                        put("packageRevision", selectedCard.second)
                        put("cardWriteScope", writeScope)
                        put("cardWriteRevision", cards.lifecycleRevision(selectedCard.first))
                        put("attachments", JSONArray(selectedCard.first.attachments.map {
                            JSONObject().put("id", it.id.value).put("filename", it.filename)
                                .put("mediaType", it.mediaType).put("sha256", it.content.value)
                        }))
                    }
                }
            } finally { Files.deleteIfExists(tmp) }
        })
    }

    private data class ReplayFile(val file: File, val session: String, val started: Long)

    private fun replayFiles(): List<ReplayFile> {
        val name = Regex("[0-9a-fA-F-]{36}\\.jsonl")
        return File(replays,"turns").listFiles().orEmpty()
            .filter { it.isFile && name.matches(it.name) }
            .mapNotNull { file ->
                file.useLines { lines ->
                    lines.mapNotNull { line -> runCatching { JSONObject(line) }.getOrNull() }
                        .firstOrNull { (it.opt("session") as? String)?.isNotBlank() == true }
                        ?.let { ReplayFile(file, it.getString("session"), it.optLong("at",file.lastModified())) }
                }
            }
            .sortedWith(compareBy({ it.started }, { it.file.name }))
    }

    private fun copyReplay(session: String, out: Writer): Int {
        var count = 0
        for (turn in replayFiles().filter { it.session == session }) {
            turn.file.forEachLine { line ->
                if (runCatching { JSONObject(line).optString("session") }.getOrNull() == session) {
                    out.appendLine(line)
                    count++
                }
            }
        }
        return count
    }


    internal fun frozenCard(project:String,root:String,ref:JSONObject):CardOrganization {
        check(ref.getString("kind")=="card" && ref.optBoolean("editable")) { "所选资料只可作为参考" }
        check(ref.has("cardWriteScope") && ref.has("cardWriteRevision")) { "此整理提案缺少原卡版本，请重新选择资料并生成提案" }
        verify(project,root,JSONArray().put(ref))
        val text=File(folder(project,root),ref.getString("sha256")+".txt").readText(Charsets.UTF_16BE)
        val card=FrozenCards(File(folder(project,root),"cards")).card(ref.getString("packageRevision"))
        check(card.id.value == ref.getString("key") && card.document == text) { "整理基线与所选卡片不符" }
        return CardOrganization(text,CardWriteTarget(ref.getString("cardWriteScope"),card.id.value,
            listOf(card.folder,card.title).filter(String::isNotEmpty).joinToString("/"),ref.getString("cardWriteRevision"),text))
    }

    fun verify(project:String,root:String,refs:JSONArray) {
        for(i in 0 until refs.length()){
            val ref=refs.getJSONObject(i)
            val hash=ref.getString("sha256")
            require(hash.matches(Regex("[0-9a-f]{64}")))
            val digest=MessageDigest.getInstance("SHA-256")
            val file=File(folder(project,root),"$hash.txt")
            check(file.isFile && file.length()==2L*ref.getInt("chars")) { "资料快照已变化" }
            file.inputStream().use { input ->
                val buf=ByteArray(65536)
                var n=input.read(buf)
                while(n!=-1){ digest.update(buf,0,n);n=input.read(buf) }
            }
            check(hex(digest.digest())==hash) { "资料快照校验失败" }
            if (ref.getString("kind") == "card")
                FrozenCards(File(folder(project, root), "cards")).verify(ref.getString("packageRevision"))
        }
    }

    private fun slice(file: File, from: Int, to: Int): String {
        val bytes = ByteArray((to - from) * 2)
        RandomAccessFile(file, "r").use { source -> source.seek(from * 2L); source.readFully(bytes) }
        return String(bytes, Charsets.UTF_16BE)
    }

    fun page(project: String, root: String, ref: JSONObject, offset: Int): JSONObject {
        val size = ref.getInt("chars")
        require(offset in 0..size)
        val hash = ref.getString("sha256")
        require(hash.matches(Regex("[0-9a-f]{64}")))
        val file = File(folder(project, root), "$hash.txt")
        check(file.isFile && file.length() == 2L * size) { "资料快照已变化" }
        val end = minOf(size.toLong(), offset.toLong() + 4000).toInt()
        val from = if (offset in 1 until size && slice(file, offset, offset + 1)[0].isLowSurrogate()) offset - 1 else offset
        val to = if (end in 1 until size && slice(file, end, end + 1)[0].isLowSurrogate()) end + 1 else end
        return JSONObject().put("text", slice(file, from, to)).put("sha256", hash).apply { if (to < size) put("nextOffset", to) }
    }

    fun original(project: String, root: String, ref: JSONObject, attachment: String, offset: Long): JSONObject {
        require(ref.getString("kind") == "card")
        val range = FrozenCards(File(folder(project, root), "cards"))
            .readOriginal(ref.getString("packageRevision"), AttachmentId(attachment), offset)
        return JSONObject().put("base64", range.base64).put("size", range.total).apply {
            range.next?.let { put("nextOffset", it) }
        }
    }

    internal fun project(project:String,root:String,refs:JSONArray,context:TicketContext):JSONArray {
        val base=folder(project,root)
        return JSONArray((0 until refs.length()).map { index ->
            val ref=refs.getJSONObject(index)
            val hash=ref.getString("sha256")
            require(hash.matches(Regex("[0-9a-f]{64}")))
            val file=File(base,"$hash.txt")
            val size=ref.getInt("chars")
            check(file.isFile && file.length()==2L*size) { "资料快照缺失或长度已变化" }
            val handle=context.registerRange("material/$index",size) { from,to ->
                slice(file, from, to)
            }
            JSONObject().put("kind",ref.getString("kind")).put("title",ref.getString("title")).put("sha256",hash).put("text",handle)
                .apply { ref.optJSONArray("attachments")?.let { put("attachments", it) } }
        })
    }
}
