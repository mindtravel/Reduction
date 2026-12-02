package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** Read the archive identified by this invocation’s frozen source/attachment selection. */
class FrozenMaterialReader(
    private val originals: TaskOriginals,
    private val selection: JSONObject,
    private val checkCurrent: () -> Unit
) {
    fun read(arguments: JSONObject): String {
        checkCurrent()
        val refs = originals.inputReferences(selection)
        if (refs.isEmpty()) throw ToolProblem("unavailable", "当前调用没有已选原件")
        val index = arguments.opt("index")
        if (index == null) {
            require(!arguments.has("offset") && !arguments.has("attachment")) { "读取原件前请选择序号" }
            return JSONArray(refs.mapIndexed { i, ref ->
                checkCurrent()
                originals.verify(ref)
                JSONObject().put("index", i).put("id", ref.id).put("title", ref.name).put("kind", ref.source)
                    .put("size", ref.size).put("mediaType", ref.mediaType).put("sha256", ref.sha256)
            }).also { checkCurrent() }.toString()
        }
        require(index is Int && index in refs.indices) { "所选原件序号无效" }
        val ref = refs[index]
        if (arguments.has("attachment")) require(arguments.getString("attachment") == ref.id) { "附件不属于所选原件" }
        val offset = arguments.opt("offset") ?: 0
        require(offset is Int || offset is Long) { "原件偏移量须为整数" }
        val position = (offset as Number).toLong()
        val page = originals.page(ref, position).put("index", index).put("offsetUnit", "byte")
        // The byte page and its digest remain authoritative for binary or partial UTF-8 code points.
        if (ref.mediaType.startsWith("text/")) {
            val bytes = Base64.getDecoder().decode(page.getString("base64"))
            try { page.put("text", bytes.decodeToString(throwOnInvalidSequence = true)) }
            catch (_: java.nio.charset.CharacterCodingException) { /* The byte page can be joined by the caller. */ }
        }
        checkCurrent()
        return page.toString()
    }
}
