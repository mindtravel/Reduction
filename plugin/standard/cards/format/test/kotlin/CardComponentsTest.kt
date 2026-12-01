package com.mindtravel.reduction.card

import com.mindtravel.reduction.feature.chat.data.CardDocument
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CardComponentsTest {
    private fun card(contents: String) = "<!doctype html><html><body>$contents</body></html>"
    private fun request(source: String, change: JSONObject? = null, files: JSONObject? = null) =
        JSONObject().put("source", source).put("change", change).put("files", files)

    private fun apply(source: String, change: JSONObject? = null) = CardComponents.apply(request(source, change))
    private fun directory(source: String): JSONArray = apply(source).getJSONArray("blocks")

    private fun attachment(name: String, type: String, text: String? = null) =
        JSONObject().put("id", "0123456789abcdef0123456789abcdef").put("name", name)
            .put("type", type).put("text", text)

    private fun prepare(file: JSONObject): JSONObject =
        JSONObject(CardComponentBridge.prepare(JSONObject().put("attachment", file).toString()))

    @Test fun attachmentRoutingResolvesMimeAndExtensionConflictsInOrder() {
        val cases = listOf(
            Triple("article.pdf", "image/png", "section[data-pdf-group]"),
            Triple("article.md", "audio/wav", "audio"),
            Triple("sample.CPP", "text/plain", "pre[data-card-source]"),
            Triple("sample.png", "", "img"),
            Triple("sample.png", "application/octet-stream", "img"),
            Triple("sample.png", "application/x-unknown", "p > a"),
            Triple("clip.webm", "Audio/WebM; codecs=opus", "audio"),
            Triple("clip.webm", "", "video"),
            Triple("plain", "text/custom", "figure > p"),
            Triple("opaque", "text", "p > a")
        )
        for ((name, type, selector) in cases) {
            val html = prepare(attachment(name, type, "# Test")).getString("html")
            assertEquals("$name ($type)", 1, Jsoup.parseBodyFragment(html).select(selector).size)
        }

        for ((ext, tag) in mapOf("webm" to "audio", "m4v" to "img", "mp4" to "video")) {
            val reference = "media:m0123456789ab.$ext"
            val legacy = Jsoup.parse(CardDocument.from("![original]($reference)"))
            assertEquals(reference, legacy.selectFirst("$tag[data-attachment]")?.attr("data-attachment"))
        }
    }

    @Test fun eachAttachmentConvertsToOneVisibleBlockInAnOtherwiseEmptyCard() {
        val cases = listOf(
            attachment("sample.txt", "text/plain", "first\nsecond <script>") to "figure p",
            attachment("main.cpp", "", "\n  int value = a < b;\n") to "pre[data-card-source=main.cpp] code",
            attachment("report.md", "text/markdown", "# Heading") to "h1",
            attachment("photo.png", "") to "figure img",
            attachment("voice.ogg", "audio/ogg") to "figure audio[controls]",
            attachment("clip.mp4", "application/octet-stream") to "figure video[controls]",
            attachment("slides.pdf", "application/pdf") to "section[data-pdf-group] p[data-pdf-version] > a",
            attachment("archive.unknown", "application/octet-stream") to "p > a"
        )
        for ((file, selector) in cases) {
            val change = JSONObject().put("type", "attachment").put("attachment", file)
            val source = apply("", change).getString("source")
            val doc = Jsoup.parse(source)
            assertEquals(1, doc.body().childrenSize())
            assertEquals(1, directory(source).length())
            assertEquals(1, doc.select(selector).size)
            assertEquals("media:" + file.getString("id"), doc.selectFirst("[data-attachment]")!!.attr("data-attachment"))
            assertEquals(1, Jsoup.parseBodyFragment(prepare(file).getString("html")).body().childrenSize())
        }
        val file = attachment("main.cpp", "text/plain")
        assertTrue(prepare(file).getBoolean("wantsText"))
        val fallback = Jsoup.parseBodyFragment(prepare(file).getString("html"))
        assertEquals("main.cpp", fallback.selectFirst("p > a")!!.text())
        val source = "\n  int value = a < b;\n// </code><b>literal</b>"
        val code = Jsoup.parseBodyFragment(prepare(file.put("text", source)).getString("html"))
        assertEquals(file.getString("id"), code.selectFirst("figure")!!.attr("data-card-derived-from"))
        assertEquals(source, code.selectFirst("code")!!.wholeText())
        assertFalse(code.select("b").isNotEmpty())
        val empty = attachment("empty.txt", "text/plain", "")
        assertFalse(prepare(empty).getBoolean("wantsText"))
        assertEquals("empty.txt", Jsoup.parseBodyFragment(prepare(empty).getString("html")).selectFirst("a")!!.text())
        assertTrue(prepare(attachment("broken.txt", "text/plain", "one\u0000two")).getString("html").startsWith("<p>"))
        val imported = Jsoup.parseBodyFragment(prepare(attachment("read.md", "text/markdown",
            "![unknown](/card-media/file/ffffffffffffffffffffffffffffffff) [unknown](media:m123456789abc.mp3)")).getString("html"))
        assertEquals(1, imported.select("[data-attachment]").size)
        assertTrue(imported.select("[src], [href]").isEmpty())
        assertTrue(imported.body().text().contains("unknown"))
    }

    @Test fun attachmentsUseExistingBeforeAfterReferencesAndDoNotModifyTheirNeighbors() {
        val left = "<p id='left'>Left &amp; side</p>"
        val right = "<p id='right'>Right</p>"
        val source = card(left + right)
        val file = attachment("file & <test>.bin", "application/octet-stream")
        val change = JSONObject().put("type", "attachment").put("attachment", file)
            .put("at", JSONObject().put("before", directory(source).getJSONObject(1).getString("ref")))
        val inserted = apply(source, change).getString("source")
        assertTrue(inserted.contains(left))
        assertTrue(inserted.contains(right))
        val blocks = Jsoup.parse(inserted).body().children()
        assertEquals(listOf("Left & side", "file & <test>.bin", "Right"), blocks.map { it.text() })
        assertThrows(IllegalArgumentException::class.java) { apply(inserted, change) }
        assertTrue(prepare(file.put("id", "../../invalid")).has("error"))
    }

    @Test fun directoryAcceptsEmptySourceButRequiresAnAuthoredBodyAndRejectsAnEmptyChange() {
        assertEquals(0, directory("").length())
        assertEquals("正文", directory("<html><body><p>正文</p></html>").getJSONObject(0).getString("target"))
        val missing = assertThrows(IllegalArgumentException::class.java) { directory("<html><p>正文</p></html>") }
        assertTrue(missing.message.orEmpty().contains("缺少 body"))
        assertThrows(IllegalArgumentException::class.java) { apply(card("<p>正文</p>"), JSONObject()) }
    }

    @Test fun chartValuesUseBrowserTextAndPreserveAnImplicitTableBody() {
        fun chart(value: String) = card("<table><tr><td>打车</td><td>$value</td></tr></table>")
        fun asChart(source: String) = apply(source, JSONObject()
            .put("ref", directory(source).getJSONObject(0).getString("ref")).put("view", "bar")).getString("source")

        for (value in listOf("1<br>2", "<span>1,</span><b>000.5</b>")) {
            val source = asChart(chart(value))
            assertEquals("bar", Jsoup.parse(source).selectFirst("table")!!.attr("data-chart"))
            assertFalse(source.contains("<tbody>"))
        }
        val changed = apply(asChart(chart("86")), JSONObject().put("row", "打车").put("text", "68")).getString("source")
        assertFalse(changed.contains("<tbody>"))
        assertEquals("68", Jsoup.parse(changed).select("td").last()!!.text())
    }

    @Test fun numberSyntaxAgreesWithWebChartFixtures() {
        val fixture = requireNotNull(javaClass.getResourceAsStream("chart-values.json")).bufferedReader()
            .use { JSONArray(it.readText()) }
        for (index in 0 until fixture.length()) {
            val data = fixture.getJSONObject(index)
            val values = data.getJSONArray("values")
            val rows = JSONArray()
            for (row in 0 until values.length()) rows.put(JSONArray().put("项目").put(values.getString(row)))
            val change = JSONObject().put("type", "table").put("rows", rows).put("view", "share")
            val accepted = runCatching { apply("", change) }.isSuccess
            assertEquals(data.getString("name"), data.getBoolean("valid"), accepted)
        }
    }

    @Test fun revisionAndReferencesMatchExistingDocuments() {
        val source = card("<p>相同</p><p>相同</p><p></p><figure><img data-attachment=\"media:m0a4c986e4af2.png\"><figcaption>原件</figcaption></figure>")
        val blocks = directory(source)
        assertEquals(4, blocks.length())
        assertEquals(CardComponents.revision(source) + ".1", blocks.getJSONObject(0).getString("ref"))
        assertEquals("相同", blocks.getJSONObject(0).getString("preview"))
        assertTrue(blocks.getJSONObject(2).getBoolean("empty"))
        assertEquals("m0a4c986e4af2.png", blocks.getJSONObject(3).getString("media"))
        assertEquals("原件", blocks.getJSONObject(3).getString("caption"))
        val stale = assertThrows(IllegalArgumentException::class.java) {
            apply(source.replace("相同", "已改"), JSONObject().put("ref", blocks.getJSONObject(0).getString("ref")).put("text", "不写入"))
        }
        assertTrue(stale.message.orEmpty().contains("stale_ref"))
    }

    @Test fun changingNamedCellUsesItsCaptionAndKeepsUnrelatedMarkupExact() {
        val before = "<p id='source'>原文&nbsp; &gt; 中文</p>\r\n"
        val after = "\r\n<!-- do not rewrite -->\r\n<p>尾巴</p>"
        val source = card(before + "<table data-chart='bar'><caption>十一月</caption><thead><tr><th>项目</th><th>金额</th></tr></thead>" +
            "<tbody><tr><td>打车</td><td>86</td></tr><tr><td>住宿</td><td>100</td></tr></tbody></table>" + after)
        val value = JSONObject().put("table", "十一月").put("row", "打车").put("column", "金额").put("text", "68")
        val result = apply(source, value).getString("source")
        assertTrue(result.contains(before))
        assertTrue(result.contains(after))
        assertEquals("bar", Jsoup.parse(result).selectFirst("table")!!.attr("data-chart"))
        assertEquals(listOf("打车", "68", "住宿", "100"), Jsoup.parse(result).select("tbody td").eachText())
        assertThrows(IllegalArgumentException::class.java) { apply(source, value.put("text", "无数字")) }
        assertThrows(IllegalArgumentException::class.java) {
            apply(source.replace("<td>86", "<td colspan='2'>86"), value.put("text", "68"))
        }
    }

    @Test fun positionalBridgeEditsRefuseComplexTablesWithoutProducingReplacementSource() {
        for (table in listOf("<tr><td rowspan='2'>a</td></tr><tr><td>b</td></tr>",
            "<tr><td colspan='2'>a</td></tr>", "<tr><td>a</td><td><table><tr><td>b</td></tr></table></td></tr>")) {
            val source=card("<table>$table</table>")
            val change=JSONObject().put("ref",directory(source).getJSONObject(0).getString("ref"))
                .put("cell",JSONArray(listOf(1,1))).put("text","replacement")
            val reply=JSONObject(CardComponentBridge.prepare(request(source,change).toString()))
            assertEquals("table_structure_unsupported",reply.getString("errorCode"))
            assertFalse(reply.has("source"))
        }
    }

    @Test fun movesOriginalFragmentOnceAndReportsAlreadyInPlaceOnReplayWithCurrentRefs() {
        val first = "<p data-anchor='a'>甲&nbsp;句</p>"
        val middle = "\r\n<!-- 原有间隔 -->\r\n"
        val second = "<p data-anchor='b'>乙</p>"
        val source = card(first + middle + second)
        val before = directory(source)
        fun move(entries: JSONArray, from: Int, target: Int) = JSONObject()
            .put("move", entries.getJSONObject(from).getString("ref"))
            .put("at", JSONObject().put("before", entries.getJSONObject(target).getString("ref")))
        val moved = apply(source, move(before, 1, 0))
        assertEquals("moved", moved.getString("status"))
        assertEquals(1, moved.getInt("block"))
        assertEquals(card(second + first + middle), moved.getString("source"))
        assertEquals("already_in_place", apply(moved.getString("source"), move(directory(moved.getString("source")), 0, 1)).getString("status"))
        assertThrows(IllegalArgumentException::class.java) { apply(moved.getString("source"), move(before, 1, 0)) }
    }

    @Test fun appendsRecognizedComponentsAndPreservesLiteralText() {
        var source = ""
        fun add(change: String, files: JSONObject? = null) {
            source = CardComponents.apply(request(source, JSONObject(change), files)).getString("source")
        }
        add("""{"type":"text","style":"h1","text":"摘要 < 原文"}""")
        add("""{"type":"table","caption":"测试","rows":[["样本",68]],"columns":["项目","金额"],"view":"share"}""")
        add("""{"type":"timeline","timeline":[["上午","打开卡片"]]}""")
        add("""{"type":"quote","quote":"原文 & 备注","source":"https://example.org/page"}""")
        add("""{"type":"link","url":"C:/工作区/卡片.md","text":"原件地址"}""")
        add("""{"type":"media","id":"m0a4c986e4af2.png","caption":"图片"}""", JSONObject().put("m0a4c986e4af2.png", "image/png"))
        add("""{"type":"svg","svg":"<svg viewBox=\"0 0 1 1\"><rect width=\"1\" height=\"1\"/></svg>"}""")
        val doc = Jsoup.parse(source)
        assertEquals("摘要 < 原文", doc.selectFirst("h1")!!.text())
        assertEquals("share", doc.selectFirst("table")!!.attr("data-chart"))
        assertEquals("上午 · 打开卡片", doc.selectFirst("ol[data-timeline] li")!!.text())
        assertEquals("example.org", doc.selectFirst("blockquote[cite] a")!!.text())
        assertEquals("原件地址", doc.selectFirst("a[data-path]")!!.text())
        assertEquals("图片", doc.selectFirst("figcaption")!!.text())
        assertTrue(source.contains("viewBox=\"0 0 1 1\""))
    }

    @Test fun scopedNotesAndMixedTextKeepTheirAuthoredBoundaries() {
        val source = card("<p>同一备注</p><p>开头 <strong>{note:同一备注}</strong> 结尾</p><p title=\"禁止标注\">安全</p>")
        val ref = directory(source).getJSONObject(1).getString("ref")
        val noted = apply(source, JSONObject().put("ref", ref).put("note", "同一备注")).getString("source")
        assertEquals(source.replace("{note:同一备注}", "<card-private>同一备注</card-private>"), noted)
        assertThrows(IllegalArgumentException::class.java) { apply(source, JSONObject().put("note", "禁止标注")) }
        val mixed = apply(noted, JSONObject().put("ref", directory(noted).getJSONObject(1).getString("ref"))
            .put("old", "结尾").put("text", "收尾 < 没改其他部分")).getString("source")
        assertTrue(mixed.contains("<strong><card-private>同一备注</card-private></strong>"))
        assertTrue(mixed.contains("收尾 &lt; 没改其他部分"))
        assertFalse(mixed.contains("{note:"))
    }
}
