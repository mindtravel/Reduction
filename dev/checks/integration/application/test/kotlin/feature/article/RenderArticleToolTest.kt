package com.mindtravel.reduction.checks.application.feature.article

import com.mindtravel.reduction.plugin.standard.cards.export.ArticleBuilder
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.plugin.tool.article.RenderArticleTool

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.services.ArticleRenderOutput
import com.mindtravel.reduction.runtime.api.services.ArticleRenderer
import com.mindtravel.reduction.runtime.api.workflow.WorkerExecutionReceipt
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class RenderArticleToolTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private val assets = File(requireNotNull(System.getProperty("reduction.webAssets")))
    private val cards by lazy { com.mindtravel.reduction.checks.application.feature.chat.data.testCards(temporary.newFolder()) }
    private val builder by lazy {
        ArticleBuilder(asset = { File(assets, it).readText() }, assetBytes = { File(assets, it).readBytes() }, card = { cards.read(it) })
    }

    private fun text(page: String, id: String): String {
        val block = Regex("<script id=\"$id\" type=\"text/plain\">([A-Za-z0-9+/=]*)</script>").find(page)!!.groupValues[1]
        return String(Base64.getDecoder().decode(block), Charsets.UTF_8)
    }

    @Test
    fun theBuilderPageCarriesEverythingItNeedsAndNothingInTheArticleCanBreakIt() {
        val source = "# 标题\n\n正文 </script><script>alert(1)</script> <!-- 注释 --> [[data]] {{body}}\n\n![图](media:m0123456789ab.png)"
        val page = builder.page(source, mapOf("m0123456789ab.png" to "data:image/png;base64,QUJD"))
        // Every place is filled, and what is text for the page to read is carried as base64.
        assertFalse(Regex("\\[\\[(libraries|build|components|chart|tables|static-media|resource-address|template|style|markdown-style|katex-style|data)]]").containsMatchIn(page.substringAfter("<head>")))
        val data = JSONObject(text(page, "article-data"))
        assertEquals(source, data.getString("source"))
        assertEquals("data:image/png;base64,QUJD", data.getJSONObject("media").getString("m0123456789ab.png"))
        assertEquals(File(assets, "article/template.html").readText(), text(page, "article-template"))
        assertEquals(File(assets, "article/article.css").readText(), text(page, "article-style"))
        assertEquals(File(assets, "css/markdown.css").readText(), text(page, "article-markdown"))
        // The fonts of formulas are inside, so the page is the same wherever it is opened.
        val katex = text(page, "article-katex")
        assertTrue(katex.contains("url(data:font/woff2;base64,") && !katex.contains("url(fonts/"))
        // The page ends where it should: nothing carried in it closed a script early.
        assertEquals(8, Regex("</script>").findAll(page).count())
        val renderer = File(assets, "js/components/html/markdown-renderer.js").readText().replace("</script", "<\\/script", ignoreCase = true)
        assertTrue(page.contains(renderer))
        val components = File(assets, "plugins/card/components.js").readText()
        assertTrue(page.contains(components))
        assertTrue(page.indexOf(renderer) < page.indexOf(components))
        for (module in listOf("article/build.js", "plugins/card/chart-table.js", "plugins/card/text-tables.js", "plugins/card/static-media.js", "plugins/card/resource-address.js")) {
            assertTrue(module, page.contains(Base64.getEncoder().encodeToString(File(assets, module).readBytes())))
        }
        assertTrue(page.contains("ArticleBuild.page("))
    }

    @Test
    fun theUsersOwnTemplateCardsAreUsedWhenTheyCanBeAndSaidOfWhenTheyCannot() {
        assertEquals(File(assets, "article/template.html").readText(), builder.template())
        assertNull(builder.templateProblem())
        cards.save(ArticleBuilder.STYLE_CARD, "```css\nbody { color: red; }\n```")
        assertEquals("body { color: red; }", builder.style())
        cards.save(ArticleBuilder.TEMPLATE_CARD, "<html><style>{{style}}</style><title>{{title}}</title><h1>{{title}}</h1>{{body}}</html>")
        assertTrue(builder.template().startsWith("<html><style>"))
        assertNull(builder.templateProblem())
        // One that leaves a place out is not used, and the reason is given.
        cards.save(ArticleBuilder.TEMPLATE_CARD, "<html>{{body}}</html>")
        assertEquals(File(assets, "article/template.html").readText(), builder.template())
        assertTrue(builder.templateProblem()!!.contains("现在用的是自带模板"))
    }

    /** A computer that answers the render script as the real one does, and keeps what it was sent. */
    private class Computer(private val answer: String) : PcGateway {
        var command = ""
        var page = ""
        override fun exec(profile: PcProfile, command: String): String = ""
        override fun send(profile: PcProfile, command: String, input: ByteArray): String {
            this.command = command
            page = String(input, Charsets.UTF_8)
            return answer
        }
        override fun connect(profile: PcProfile) = Unit
        override fun isConnected() = true
        override fun info(profile: PcProfile): PcInfo = throw UnsupportedOperationException()
        override fun watchUpdates(profile: PcProfile, manifestUrl: String, onLine: (String) -> Unit) = AutoCloseable { }
        override fun publicKey() = ""
        override fun close() = Unit
    }

    /** The same shell round trip the desktop uses: one base64 script, the page on stdin, receipts on stdout. */
    private class PcRenderer(private val gateway: PcGateway, private val profile: PcProfile) : ArticleRenderer {
        override val isConfigured get() = profile.host.isNotBlank() && profile.user.isNotBlank()

        override fun render(script: String, filename: String, page: ByteArray): ArticleRenderOutput {
            val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_8))
            val quoted = "'" + filename.replace("'", "'\\''") + "'"
            val command = "f=\$(mktemp) && echo $encoded | base64 -d > \"\$f\" && sh \"\$f\" " +
                quoted + "; s=\$?; rm -f \"\$f\"; exit \$s"
            val output = gateway.send(profile, command, page)
            return ArticleRenderOutput(output, WorkerExecutionReceipt.parse("STATE done 0\n$output").images)
        }
    }

    private fun renderScript() = requireNotNull(javaClass.getResourceAsStream("/harness/render-article.sh"))
        .bufferedReader().use { it.readText() }

    private fun tool(computer: Computer) = RenderArticleTool(
        cards, builder, PcRenderer(computer, PcProfile("h", 22, "u"))
    ) { renderScript() }

    private fun call(tool: RenderArticleTool, vararg pairs: Pair<String, String>) = tool.execute(JSONObject(pairs.toMap()).toString())

    @Test
    fun privateCardPermissionAppliesToEveryClipboardSelection() {
        val source = "<html><body><pre data-card-source=\"demo.js\">private</pre></body></html>"
        val id = cards.create("Clipboard fixture/private", source)
        cards.store.transaction { setSharingPolicy(sharingPolicy().copy(privateRoots = setOf("Clipboard fixture"))) }
        assertTrue(cards.privateForSharing(id.value))
        for (kind in listOf("whole", "block", "source")) {
            val request = JSONObject().put("card", id.value).put("kind", kind).put("source", source)
            if (kind != "whole") request.put("selection",JSONObject().put("format","html")
                .put("start",source.indexOf("<pre")).put("end",source.indexOf("</pre>")+6)
                .put("sourceSha256",java.security.MessageDigest.getInstance("SHA-256").digest(source.toByteArray()).joinToString("") { "%02x".format(it) }))
            val result = JSONObject(builder.publicClipboard(request.toString(), cards::requireShareable))
            assertFalse(result.has("text"))
            assertTrue(result.getString("error").contains("私人范围"))
        }
    }

    @Test
    fun changingPrivacyBeforeSendPreventsTheRemoteRender() {
        var selected = "redact-private"
        val readAsset = { path: String -> File(assets, path).readText() }
        val article = ArticleBuilder(readAsset, { File(assets, it).readBytes() }, cards::read,
            PublicCardPrivacy.builtIn(readAsset) { selected })
        val computer = Computer("unreachable")
        cards.save("稿子", "<p>公开</p><card-private>仅作者可见</card-private>")
        val render = RenderArticleTool(cards, article, PcRenderer(computer, PcProfile("h", 22, "u"))) {
            selected = "block-private"
            renderScript()
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { call(render, "card" to "稿子") }
        assertTrue(computer.command.isEmpty())
    }

    @Test
    fun aCardIsDrawnOnTheComputerAndThePictureComesBackToBeLookedAt() {
        val picture = cards.saveMedia(byteArrayOf(1, 2, 3), "png")!!
        val text = "# 稿子\n\n正文。\n\n![图](media:$picture)"
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            cards.save("产品/公众号文章/原文", text + "\n![缺的](media:m000000000000.png)")
        }
        cards.save("产品/公众号文章/原文", text)
        val computer = Computer("PATH /home/u/reduction-agents/articles/原文.png\nSIZE 1080 4200\nSHOWN top 3600 of 4200\n\n=====IMAGE article.jpeg image/jpeg=====\nQUJD")
        val tool = tool(computer)

        val said = call(tool, "card" to "产品/公众号文章/原文")
        assertTrue(said, said.startsWith("出好了：/home/u/reduction-agents/articles/原文.png（1080×4200）"))
        assertTrue(said, said.contains("开头 3600 像素") && said.contains("画面随后给出"))
        assertFalse(said, said.contains("图里是空的"))
        val shown = tool.pictures().single()
        assertEquals(listOf("「产品/公众号文章/原文」的长图", "image/jpeg", "QUJD"), listOf(shown.name, shown.mediaType, shown.base64))
        // What went to the computer: the card's own name for the file, and the page with the article and its picture in it.
        assertTrue(computer.command, computer.command.contains("'原文'"))
        val data = JSONObject(text(computer.page, "article-data"))
        assertEquals(cards.document("产品/公众号文章/原文"), data.getString("source"))
        assertEquals("data:image/png;base64,AQID", data.getJSONObject("media").getString(picture))
        // The card is as it was.
        assertEquals(text, cards.read("产品/公众号文章/原文"))
    }

    @Test
    fun thePublishedPageCarriesOnlyReferencedPublicOriginalsFromThisCard() {
        cards.save("文章", "<html><body><h1>图表</h1></body></html>")
        val sourceBytes = "public sample and private phrase".toByteArray()
        val file = cards.attach("文章", "demo.js", "text/javascript", sourceBytes.inputStream())
        val picture = cards.attach("文章", "photo.png", "image/png", byteArrayOf(1, 2).inputStream())
        val unused = cards.attach("文章", "unused.bin", "application/octet-stream", byteArrayOf(3).inputStream())
        val author = """<html><body><h1>图表</h1><table data-chart="bar"><tbody><tr><td>A</td><td>2</td></tr></tbody></table>
            <figure data-card-derived-from="${file.id.value}"><pre data-card-source="demo.js"><code>public sample and <card-private>private phrase</card-private></code></pre>
            <figcaption><a data-attachment="media:${file.id.value}">原件</a></figcaption></figure>
            <img data-attachment="media:${picture.id.value}"><pre>media:${unused.id.value}</pre></body></html>""".trimIndent()
        cards.save("文章", author)
        val computer = Computer("PATH /x/article.png\nSIZE 1080 600\n")
        call(tool(computer), "card" to "文章")
        val data = JSONObject(text(computer.page, "article-data"))
        val public = data.getString("source")
        assertFalse(public.contains("private phrase") || public.contains(file.id.value) || public.contains("demo.js"))
        val media = data.getJSONObject("media")
        assertEquals(setOf(picture.id.value), media.keySet())
        assertEquals("data:image/png;base64,AQI=", media.getString(picture.id.value))
        assertEquals(author, cards.document("文章"))
    }

    @Test
    fun aDrawingAttachedToTheCardGoesIntoThePageAsADrawing() {
        val id = cards.saveMedia("<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray(), "svg")!!
        cards.save("稿子", "![图](media:$id)")
        val computer = Computer("PATH /x/稿子.png\nSIZE 1080 600\n")
        call(tool(computer), "card" to "稿子")
        val address = JSONObject(text(computer.page, "article-data")).getJSONObject("media").getString(id)
        assertTrue(address, address.startsWith("data:image/svg+xml;base64,"))
    }

    @Test
    fun whatGoesWrongOnTheComputerIsSaidAndNothingIsShown() {
        cards.save("稿子", "正文")
        val tool = tool(Computer("出图失败：这台电脑上没有 Chrome 或 Chromium\n"))
        assertEquals("出图失败：这台电脑上没有 Chrome 或 Chromium", call(tool, "card" to "稿子"))
        assertTrue(tool.pictures().isEmpty())
        assertTrue(call(tool, "card" to "没有").startsWith("没有名为“没有”的卡片"))
        assertTrue(call(tool).startsWith("没有生效"))
    }

    @Test
    fun theTemplateIsWrittenOutAsCardsOnceAndNeverOverWhatIsThere() {
        val tool = tool(Computer(""))
        val first = call(tool, "action" to "template")
        assertTrue(first, first.startsWith("写好了：${ArticleBuilder.TEMPLATE_CARD}、${ArticleBuilder.STYLE_CARD}"))
        // Read back through the builder they are exactly the bundled ones.
        assertEquals(File(assets, "article/template.html").readText().trim(), builder.template())
        assertEquals(File(assets, "article/article.css").readText().trim(), builder.style())
        cards.save(ArticleBuilder.STYLE_CARD, "```css\nbody { color: red; }\n```")
        assertTrue(call(tool, "action" to "template").startsWith("已经有了，没有覆盖"))
        assertEquals("body { color: red; }", builder.style())
    }
}
