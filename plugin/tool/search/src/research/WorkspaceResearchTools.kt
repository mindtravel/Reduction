package com.mindtravel.reduction.plugin.tool.search.research

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.workspace.PaperOriginal

import com.mindtravel.reduction.runtime.workspace.TicketPaperArtifacts

import com.mindtravel.reduction.runtime.api.ToolOperationRetry

import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect

import com.mindtravel.reduction.runtime.loading.tool.PdfSource

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

class WorkspaceResearchTools(
    private val ticket: () -> JSONObject, private val save: ((JSONObject) -> Unit) -> JSONObject,
    private val directory: File, private val signal: CancelSignal, private val network: ToolOperationRetry,
    private val alphaKey: () -> String, private val prepareQuery: (JSONObject) -> JSONObject
) {
    companion object {
        val paperSpec = ToolSpec("arxiv_pdf", ModelText.text("tool/arxiv_pdf/description"), listOf(
            ToolParam("deliverable", ModelText.text("tool/arxiv_pdf/param/deliverable"), false),
            ToolParam("id",ModelText.text("tool/arxiv_pdf/param/id"))
        ))
        val discoverySpec = ToolSpec("alphaxiv_discover", ModelText.text("tool/alphaxiv_discover/description"), listOf(
            ToolParam("topic", ModelText.text("tool/alphaxiv_discover/param/topic"), false, jsonType = JsonType.Integer),
            ToolParam("query", ModelText.text("tool/alphaxiv_discover/param/query"), false)
        ))
    }

    fun paperSource(enabled: () -> Boolean, raw: String): PdfSource {
        check(enabled()) { "本工单没有 arXiv 读取授权" }
        val result = fetch(raw, enabled)
        val id = result.getString("arxivId")
        val sha = result.getString("pdfSha256")
        val folder = TicketPaperArtifacts.folder(directory, ticket(), id)
        return PdfSource(File(folder, "original.pdf"), id, result.getString("source"), sha)
    }

    fun register(catalog: WorkspaceToolCatalog, paperEnabled: () -> Boolean, alphaEnabled: () -> Boolean) {
        catalog.register(paperSpec, "arxiv", paperEnabled, effect = { WorkspaceToolEffect.REPEATABLE },
            metadata = CapabilityMetadata(risk = CapabilityRisk.READ,
                resources = setOf(CapabilityResource.NETWORK))) { args ->
            require(args.keySet().all { it in setOf("id","summary","deliverable") })
            fetch(args.getString("id"), paperEnabled).toString()
        }
        catalog.register(discoverySpec,
            "alphaxiv", alphaEnabled, effect = { WorkspaceToolEffect.REPEATABLE },
            metadata = CapabilityMetadata(risk = CapabilityRisk.READ,
                resources = setOf(CapabilityResource.NETWORK))) { args ->
            val goal = ticket().getString("goal")
            val topics = goal.split(Regex("[。！？；，,;!?\\n]+")).map(String::trim)
                .filter(String::isNotEmpty).flatMap { it.chunked(3000) }.distinct()
            val question = if (args.has("query")) {
                val literal = args.getString("query").trim()
                require(!args.has("topic") && literal.length in 1..3000 && literal in goal)
                literal
            } else {
                val choice = args.opt("topic")
                require(choice is Int && choice in 1..topics.size) { "请选择一个公开主题编号" }
                topics[choice - 1]
            }
            val current = ticket()
            if (alphaKey().isBlank()) throw com.mindtravel.reduction.runtime.loading.tool.ToolProblem("not_configured", "请在研究插件设置中配置 alphaXiv")
            val cached = current.optJSONObject("query")
            val query = if (cached?.optString("question") == question) cached else
                AlphaXivResearch.query(prepareQuery(JSONObject().put("question", question)).put("question", question)).also { q ->
                    save { it.put("query", q) }
                }
            network.run { check(alphaEnabled()); AlphaXivResearch.discover(query, alphaKey(), signal) }
        }
    }

    private fun fetch(raw: String, enabled: () -> Boolean): JSONObject {
        val requested = PaperOriginal.identify(raw)
        val current = ticket()
        val saved = current.optJSONObject("paperVersions")?.optString(requested).orEmpty()
        val primary = current.optString("arxivId")
        val id = when {
            saved.isNotBlank() -> saved
            current.optString("requestedArxivId") == requested && primary.isNotBlank() -> primary
            primary == requested && File(directory, "original.pdf").isFile -> primary
            else -> network.run { check(enabled()); ArxivPaper.pin(requested, signal) }
        }
        val pinned = save { t ->
            val versions = t.optJSONObject("paperVersions") ?: JSONObject()
            t.put("paperVersions", versions.put(requested, id))
            if (t.optString("arxivId").isEmpty() || t.optString("arxivId") == requested) {
                t.put("arxivId", id)
                if (requested != id) t.put("requestedArxivId", requested)
            }
        }
        val folder = TicketPaperArtifacts.folder(directory, pinned, id)
        val sha = network.run { check(enabled()); ArxivPaper.fetch(id, folder.toPath(), signal) }
        val receipt = JSONObject().put("arxivId", id).put("pdfSha256", sha)
        save { t ->
            val rows = TicketPaperArtifacts.list(t)
            val previous = rows.find { it.getString("arxivId") == id }
            check(previous == null || previous.getString("pdfSha256") == sha) { "原件校验值已变化" }
            t.put("papers", JSONArray(if (previous == null) rows + receipt else rows))
            t.put("artifactDir", directory.absolutePath)
        }
        val source = PaperOriginal.pdfUrl(id)
        return receipt.put("deliveryText", source).put("source", source).put("ticket", current.getString("id"))
    }
}
