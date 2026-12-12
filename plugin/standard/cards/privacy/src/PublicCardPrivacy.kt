package com.mindtravel.reduction.plugin.standard.cards.privacy

import com.mindtravel.reduction.plugin.standard.cards.format.privacy.CardPrivacy
import com.mindtravel.reduction.plugin.standard.cards.format.CardResourceAddress
import com.mindtravel.reduction.plugin.standard.cards.format.privacy.CardPrivacyAttachments
import com.mindtravel.reduction.plugin.standard.cards.format.privacy.CardPrivacyClipboard

import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

/** Public destinations must use this projection even when called outside a settings page. */
class PublicCardPrivacy(
    catalog: () -> String,
    projections: Map<String, (String) -> String>,
    private val selected: () -> String? = { null },
    private val packages: com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages? = null
) {
    private val installed = projections.toMap()
    private val profiles by lazy {
        val entries = JSONArray(catalog())
        (0 until entries.length()).map(entries::getJSONObject).associateBy { it.getString("id") }.also { profiles ->
            require(profiles.size == entries.length() && profiles.values.all {
                it.getString("exclusiveGroup") == "public-card" && it.getString("projection") in installed
            }) { "公开导出的隐私插件目录无效" }
        }
    }
    private val defaultId by lazy { profiles.values.single { it.optBoolean("default") }.getString("id") }

    fun profile(id: String? = selected()): String = (id ?: defaultId).also {
        require(it in profiles || packages?.active("public-card")?.id == it) { "公开导出的隐私规则无效" }
    }

    fun project(source: String): String = withProjection { markup, redact ->
        val public = redact(markup(source)).also(::checkMarkers)
        val filtered = CardPrivacyAttachments.project(source, public, markdown = !fullHtml.containsMatchIn(source))
        if (filtered === public) public else redact(filtered).also(::checkMarkers)
    }

    fun clipboard(request: String, requireShareable: (String) -> Unit): String = try {
        val input = JSONObject(request)
        val card = input.getString("card")
        val kind = input.getString("kind")
        val source = input.getString("source")
        require(kind in setOf("whole", "block", "source", "file") && (kind != "file" || card.isEmpty()))
        if (card.isNotEmpty()) requireShareable(card)
        require(!input.has("fragment")) { "复制请求使用旧片段格式，请刷新阅读内容" }
        require((kind in setOf("block", "source")) == input.has("selection")) { "复制请求缺少原始组件定位" }
        val text = withProjection { markup, redact ->
            if (kind == "file") redact(source) else {
                val document = markup(source).also(::checkMarkers)
                val html = if (fullHtml.containsMatchIn(document)) document else CardDocument.from(document)
                val selected = if (kind == "whole") html else {
                    val selection = input.getJSONObject("selection")
                    val original = CardPrivacyClipboard.resolve(source, selection)
                    val public = markup(original).also(::checkMarkers)
                    if (selection.getString("format") == "markdown") CardDocument.from(public) else public
                }
                val body = Jsoup.parse(selected).body()
                body.select("script,style,template,[hidden],[aria-hidden=true],[data-card-private]").remove()
                val content = if (kind == "whole") body else body.selectFirst("pre") ?: body.children().singleOrNull() ?: body
                val visible = clipboardText(content)
                redact(if (kind == "whole") visible.trim() else visible)
            }
        }
        if (card.isNotEmpty()) requireShareable(card)
        JSONObject().put("text", text).toString()
    } catch (failure: Exception) {
        JSONObject().put("error", failure.message ?: "无法确认复制内容的隐私规则").toString()
    }

    private fun clipboardText(content: Element): String {
        for (table in content.select("table").asReversed()) {
            val lines = buildList {
                fun cellText(cell: Element) = cell.wholeText().replace(Regex("[\\t\\r\\n]+"), " ").trim()
                table.children().firstOrNull { it.normalName() == "caption" }?.let { add(cellText(it)) }
                for (row in table.select("tr").filter { it.closest("table") === table }) {
                    val cells = row.children().filter { it.normalName() in setOf("th", "td") }
                    add(cells.joinToString("\t", transform = ::cellText))
                }
            }.joinToString("\n")
            if (table === content) return lines
            table.replaceWith(TextNode("\n$lines\n"))
        }
        return content.wholeText()
    }

    private fun checkMarkers(text: String) {
        projectMarkup(text, rejectMarked = true)
    }

    private fun withProjection(project: ((String) -> String, (String) -> String) -> String): String {
        val id = profile()
        val extension = packages?.active("public-card")?.takeIf { it.id == id }
        val observed=extension?.let { com.mindtravel.reduction.runtime.loading.settings.PluginDiagnostics.runtime(
            com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current,it.id,it.epoch,"public_card_projection",scope="privacy_projection") }
        try {
        val projection = if (extension == null) profiles.getValue(id).getString("projection") else "remove-marked"
        fun redact(source: String): String {
            val terms = extension?.provider?.getJSONArray("redact") ?: return source
            var public = source
            for (i in 0 until terms.length()) public = public.replace(terms.getString(i), "")
            require((0 until terms.length()).none { public.contains(terms.getString(it)) }) { "公开投影仍含受限文本" }
            return public
        }
        val public = project(installed.getValue(projection), ::redact)
        if (extension != null) check(packages?.isCurrent(extension) == true) { "公开导出的隐私规则已变化" }
        check(profile() == id) { "公开导出的隐私规则已变化" }
        observed?.runtimeReturned(public,"returned")
        return public
        } catch(failure:Throwable) { observed?.runtimeFailed(failure); throw failure }
    }

    companion object {
        private val fullHtml = Regex("""^\s*(?:<!doctype\s+html\b|<html\b)""", RegexOption.IGNORE_CASE)
        private fun projectMarkup(source: String, rejectMarked: Boolean = false): String =
            if (fullHtml.containsMatchIn(source)) CardPrivacy.projectHtml(source, rejectMarked)
            else CardPrivacy.projectMarkdown(source, rejectMarked)

        fun builtIn(asset: (String) -> String, selected: () -> String? = { null }): PublicCardPrivacy = builtIn(asset,selected,null)

        fun builtIn(asset: (String) -> String, selected: () -> String?,
                    packages: com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages?): PublicCardPrivacy {
            return PublicCardPrivacy({ asset("plugins/privacy-catalog.json") }, mapOf(
                "remove-marked" to { source -> projectMarkup(source) },
                "reject-marked" to { source -> projectMarkup(source, rejectMarked = true) }
            ), selected, packages)
        }

        fun mediaReferenceFilter(source: String): (String) -> Boolean {
            return authoredAttachmentAddresses(source).mapNotNull(CardResourceAddress::attachmentId).toSet()::contains
        }

        fun hasMediaReference(source: String, id: String): Boolean = mediaReferenceFilter(source)(id)
    }
}
