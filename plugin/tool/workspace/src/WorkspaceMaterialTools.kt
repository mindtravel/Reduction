package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect

import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class WorkspaceMaterialTools(
    private val readPage: (String, String, JSONObject, Int) -> JSONObject,
    private val readOriginal: (String, String, JSONObject, String, Long) -> JSONObject,
    private val organize: (String, String, JSONArray, JSONObject, (JSONObject) -> String) -> JSONArray,
    private val ticket: () -> JSONObject, private val save: ((JSONObject) -> Unit) -> JSONObject,
    private val propose: (JSONObject) -> String
) {
    companion object {
        val readSpec = ToolSpec("read_selected_materials", "列出本次选定的资料；传入序号后读取快照原文。", listOf(
            ToolParam("index", "所选资料的序号，从零开始", false, jsonType = JsonType.Integer),
            ToolParam("offset", "正文字符或原件字节续读位置", false, jsonType = JsonType.Integer),
            ToolParam("attachment", "选中卡片快照中的附件 ID，读取原件分块", false)
        ))
        val organizeSpec = ToolSpec("organize_cards", "生成选定卡片的整理预览，由用户确认后应用。", listOf(
            ToolParam("deliverable", "交付到工单指定成果时填写目标编号。", false),
            ToolParam("cards", "需求中点名的卡片；默认使用本任务已选卡片", false, jsonType = JsonType.Array, items = JsonType.Text)
        ))
    }

    fun register(catalog: WorkspaceToolCatalog, canRead: () -> Boolean, canOrganize: () -> Boolean) {
        catalog.register(readSpec, "builtin", canRead, effect = { WorkspaceToolEffect.REPEATABLE }) { args ->
            val t = ticket()
            val refs = t.optJSONArray("materials") ?: JSONArray()
            if (!args.has("index")) JSONArray((0 until refs.length()).map { i ->
                val row = refs.getJSONObject(i)
                JSONObject().put("index", i).put("title", row.getString("title")).put("kind", row.getString("kind")).put("chars", row.getInt("chars"))
                    .apply { row.optJSONArray("attachments")?.let { put("attachments", it) } }
            }).toString() else if (args.has("attachment"))
                readOriginal(t.getString("project"), t.getString("root"), refs.getJSONObject(args.getInt("index")),
                    args.getString("attachment"), args.optLong("offset", 0)).toString()
            else readPage(t.getString("project"), t.getString("root"),
                refs.getJSONObject(args.getInt("index")), args.optInt("offset", 0)).toString()
        }
        catalog.register(organizeSpec, "builtin", canOrganize, effect = { WorkspaceToolEffect.REPEATABLE }) { args ->
            val t = ticket()
            val project = t.getString("project")
            val root = t.getString("root")
            val names = args.optJSONArray("cards")
            val selected = t.optJSONArray("materials") ?: JSONArray()
            val refs = if (names == null) t.optJSONArray("organizationMaterials") ?: selected else {
                require(names.length() in 1..16)
                val inputs = (0 until names.length()).map { names.getString(it) }.distinct()
                val existing = (0 until selected.length()).map(selected::getJSONObject).filter { it.getString("kind") == "card" }.associateBy { it.getString("key") }
                require(inputs.all(existing::containsKey)) { "请先在工单中选择要整理的卡片" }
                JSONArray(inputs.map(existing::getValue))
            }
            require((0 until refs.length()).any { refs.getJSONObject(it).optString("kind") == "card" }) { "请选择要整理的卡片" }
            if (t.has("proposalBatch")) {
                val previous = t.optJSONArray("organizationMaterials") ?: selected
                require(previous.similar(refs)) { "本次任务已有另一组待确认的预览" }
                previewReceipt(t)
            } else {
                val input = JSONObject().put("goal", t.getString("goal"))
                if (t.has("revisionNote")) input.put("feedback", t.getString("revisionNote"))
                t.optJSONObject("handoff")?.let { input.put("handoff", it) }
                val proposals = organize(project, root, refs, input, propose)
                previewReceipt(save { current ->
                    current.put("organizationMaterials", refs).put("proposals", proposals).put("proposalBatch", UUID.randomUUID().toString())
                })
            }
        }
    }

    private fun previewReceipt(t: JSONObject): String = JSONObject().put("batch", t.getString("proposalBatch"))
        .put("deliveryText", "已生成 " + t.getJSONArray("proposals").length() + " 张卡片的整理建议。")
        .put("previewCount", t.getJSONArray("proposals").length()).put("ticket", t.getString("id")).toString()
}
