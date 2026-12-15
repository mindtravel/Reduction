package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect

import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class WorkspaceMaterialTools(
    private val organize: (String, String, JSONArray, JSONObject, (JSONObject) -> String) -> JSONArray,
    private val ticket: () -> JSONObject, private val save: ((JSONObject) -> Unit) -> JSONObject,
    private val propose: (JSONObject) -> String
) {
    companion object {
        val organizeSpec = ToolSpec("organize_cards", ModelText.text("tool/organize_cards/description"), listOf(
            ToolParam("deliverable", ModelText.text("tool/organize_cards/param/deliverable"), false),
            ToolParam("cards", ModelText.text("tool/organize_cards/param/cards"), false, jsonType = JsonType.Array, items = JsonType.Text)
        ))
    }

    fun register(catalog: WorkspaceToolCatalog, canOrganize: () -> Boolean) {
        catalog.register(organizeSpec, "builtin", canOrganize, effect = { WorkspaceToolEffect.REPEATABLE },
            metadata = CapabilityMetadata(provider = CapabilityProvider.CARD,
                resources = setOf(CapabilityResource.PATHS))) { args ->
            val t = ticket()
            val project = t.getString("project")
            val root = t.getString("root")
            val names = args.optJSONArray("cards")
            val selected = t.optJSONArray("materials") ?: JSONArray()
            val refs = if (names == null) t.optJSONArray("organizationMaterials") ?: selected else {
                require(names.length() in 1..16)
                val inputs = (0 until names.length()).map { names.getString(it) }.distinct()
                val existing = (0 until selected.length()).map(selected::getJSONObject).filter { it.getString("kind") == "card" }.associateBy { it.getString("key") }
                require(inputs.all(existing::containsKey)) { "请先在任务中选择要整理的卡片" }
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
