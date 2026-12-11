package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.loading.tool.ToolProblem

import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages

import com.mindtravel.reduction.runtime.loading.tool.PdfSource

import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolReceipt
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.image.RasterImageEncoder
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import org.json.JSONObject
import java.io.File
import java.util.Base64


fun pdfTextPage(doc: PDDocument, page: Int, offset: Int): JSONObject {
    require(page in 1..doc.numberOfPages) { "页码超出原文，共 ${doc.numberOfPages} 页" }
    val text = PDFTextStripper().apply { startPage = page; endPage = page }.getText(doc).trim()
    require(offset in 0..text.length)
    var end = minOf(text.length.toLong(), offset.toLong() + 12000).toInt()
    if (end < text.length && text[end].isLowSurrogate()) end++
    return JSONObject().put("page",page).put("pages",doc.numberOfPages).put("text",text.substring(offset,end)).apply {
        if (end < text.length) put("nextOffset",end)
    }
}

class WorkspaceReadTool(
    private val workspacePage: (String, Int) -> JSONObject,
    private val paper: ((String) -> PdfSource)? = null,
    private val attachment: ((String, String?) -> PdfSource)? = null,
    private val filePdf: ((String, (PdfSource) -> ToolExecution) -> ToolExecution)? = null,
    private val defaultReference: String = WorkspaceSourcePages.ROOT,
    private val imageEncoder: RasterImageEncoder? = null,
) : ChatTool {
    override val metadata = CapabilityMetadata(risk = CapabilityRisk.READ, provider = CapabilityProvider.WORKSPACE,
        resources = setOf(CapabilityResource.PATHS))
    override val spec get() = specification

    companion object {
        val specification = ToolSpec("read", ModelText.text("tool/read/description"), listOf(
            ToolParam("summary", ModelText.text("tool/read/param/summary"), false),
            ToolParam("ref", ModelText.text("tool/read/param/ref"), false),
            ToolParam("id", ModelText.text("tool/read/param/id"), false),
            ToolParam("card", ModelText.text("tool/read/param/card"), false),
            ToolParam("attachment", ModelText.text("tool/read/param/attachment"), false),
            ToolParam("page", ModelText.text("tool/read/param/page"), false, jsonType = JsonType.Integer),
            ToolParam("view", ModelText.text("tool/read/param/view"), false, listOf("image", "text")),
            ToolParam("offset", ModelText.text("tool/read/param/offset"), false, jsonType = JsonType.Integer)
        ))
    }

    private var picture: ChatImage? = null
    override fun pictures() = listOfNotNull(picture).also { picture = null }
    override fun execute(argumentsJson:String) = executeWithOutcome(argumentsJson).text
    override fun executeWithOutcome(argumentsJson:String): ToolExecution {
        picture = null
        val args = JSONObject(argumentsJson)
        require(args.keySet().all { it in setOf("ref", "id", "card", "attachment", "page", "view", "offset", "summary") })
        val offset = args.opt("offset") ?: 0
        require(offset is Int && offset >= 0) { "offset 须为非负整数" }
        val sources = listOf("ref", "id", "card").count(args::has)
        require(sources <= 1 && (!args.has("attachment") || args.has("card"))) { "请选择一个来源" }
        val ref = if (args.has("ref")) args.getString("ref") else null
        if (!args.has("page")) {
            require(!args.has("view") && !args.has("id") && !args.has("card")) { "阅读 PDF 请指定 page" }
            val result = workspacePage(ref ?: defaultReference, offset)
            val source = result.optString("ref")
            val receipts = if ((WorkspaceSourcePages.handles(source) || result.optString("kind") == "frozen") && result.has("sha256"))
                listOf(ToolReceipt("source", source, result.getString("sha256"))) else emptyList()
            return ToolExecution(result.toString(), receipts = receipts)
        }
        val page = args.opt("page")
        val view = args.optString("view","image")
        require(sources == 1 && page is Int && page > 0 && view in setOf("image", "text")) { "请选择 PDF 来源和有效页码" }
        require(view == "text" || !args.has("offset"))
        return try {
            when {
                ref != null -> (filePdf ?: throw ToolProblem("permission", "本工单没有文件 PDF 读取入口")).invoke(ref) { source -> render(source, page, view, offset) }
                args.has("card") -> render((attachment ?: throw ToolProblem("permission", "本工单没有卡片 PDF 读取授权")).invoke(
                    args.getString("card"), args.optString("attachment").ifEmpty { null }), page, view, offset)
                else -> render((paper ?: throw ToolProblem("permission", "本工单没有 arXiv 读取授权")).invoke(args.getString("id")), page, view, offset)
            }
        } catch (failure: Exception) {
            picture = null
            throw failure
        }
    }

    private fun render(source: PdfSource, page: Int, view: String, offset: Int): ToolExecution {
        val result = Loader.loadPDF(source.file).use { doc ->
            require(page <= doc.numberOfPages) { "页码超出原文，共 ${doc.numberOfPages} 页" }
            if (view == "text") pdfTextPage(doc,page,offset) else {
                val box = doc.getPage(page-1).cropBox
                val edge = maxOf(box.width,box.height)
                require(edge.isFinite() && edge > 0)
                val bitmap = PDFRenderer(doc).renderImage(page-1,minOf(3f,2400f/edge))
                val encoder = imageEncoder ?: throw ToolProblem("permission", "本工单没有 PDF 页面图像编码入口")
                val pixels = bitmap.getRGB(0, 0, bitmap.width, bitmap.height, null, 0, bitmap.width)
                var encoded = encoder.png(bitmap.width, bitmap.height, pixels)
                var mime = "image/png"
                if (encoded.size > 4_500_000) {
                    encoded = encoder.jpeg(bitmap.width, bitmap.height, pixels)
                    mime = "image/jpeg"
                }
                picture = ChatImage("${source.label} · 第 ${page} 页",mime,Base64.getEncoder().encodeToString(encoded))
                JSONObject().put("page",page).put("pages",doc.numberOfPages).put("width",bitmap.width).put("height",bitmap.height)
            }
        }
        val ref = source.reference + "#page=" + page
        result.put("source",ref).put("sha256",source.sha).put("view",view)
        if (WorkspaceSourcePages.handles(source.reference) || source.reference.startsWith("file/"))
            result.put("ref", source.reference)
        return ToolExecution(result.toString(), receipts=if (picture != null || result.optString("text").isNotEmpty())
            listOf(ToolReceipt("source",ref,source.sha)) else emptyList())
    }
}
