package com.mindtravel.reduction.plugin.standard.cards.format

import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import kotlin.random.Random

/** Common inputs for the independent ZIP and browser tests. Only the real CARD converter makes the HTML. */
object CardAttachmentFixtures {
    internal data class Original(
        val name: String,
        val mime: String,
        val kind: String,
        val bytes: ByteArray,
        val previewable: Boolean = false,
        val text: String? = null,
        val expectedText: String? = null
    ) {
        val sha256: String get() = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun toCard(id: String): String {
            val metadata = JSONObject().put("id", id).put("name", name).put("type", mime).put("text", text)
            val change = JSONObject().put("type", "attachment").put("attachment", metadata)
            return CardComponents.apply(JSONObject().put("source", "").put("change", change)).getString("source")
        }
    }

    private fun text(name: String, mime: String, kind: String, contents: String, expectedText: String = contents) =
        Original(name, mime, kind, contents.toByteArray(), text = contents, expectedText = expectedText)

    private fun media(name: String, mime: String, kind: String, base64: String, previewable: Boolean = true) =
        Original(name, mime, kind, Base64.getDecoder().decode(base64), previewable)

    internal fun knownAndMalformed(): List<Original> = listOf(
        text("说明.txt", "text/plain; charset=UTF-8", "text", "第一行\r\n<b>原文</b>\n", "<b>原文</b>"),
        Original("小端.txt", "text/plain", "text", byteArrayOf(-1, -2) + "中文😀".toByteArray(Charsets.UTF_16LE),
            text = "中文😀", expectedText = "中文😀"),
        Original("大端.txt", "text/plain", "text", byteArrayOf(-2, -1) + "甲乙".toByteArray(Charsets.UTF_16BE),
            text = "甲乙", expectedText = "甲乙"),
        text("参数.CPP", "", "source", "  int x = 4;\n"),
        text("报告.md", "TEXT/MARKDOWN; charset=utf-8", "markdown", "# 第一节\n\n- **正文**\n", "第一节"),
        // Tiny synthetic media: two PNG pixels (one transparent), 10 ms PCM silence, one red VP8 keyframe, one PDF page.
        media("透明原图.png", "image/png", "image", "iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAYAAAD0In+KAAAAD0lEQVR4nGNQPFb6nwEIAA40AlwNPYHKAAAAAElFTkSuQmCC"),
        media("原声.wav", "audio/wav", "audio", "UklGRnQAAABXQVZFZm10IBAAAAABAAEAQB8AAEAfAAABAAgAZGF0YVAAAACAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgA=="),
        media("影像.webm", "video/webm", "video", "GkXfo59ChoEBQveBAULygQRC84EIQoKEd2VibUKHgQJChYECGFOAZ0CHFUmpZqYq17GDD0JARImIQGkAAAAAAABNgIdmaXh0dXJlV0GHZml4dHVyZRZUrmubrpnXgQFzxYEBg4EBhoVWX1ZQOOCGsIEIuoEIH0O2dbfngQCjsoEAAIDQAQCdASoIAAgAAoBCJaACdLoB+AADsAD+73bX/hVuGIZqv/vYL7sF92C/1sAA"),
        media("单页.pdf", "application/pdf", "pdf", pdf, previewable = false),
        Original("无扩展名", "", "file", byteArrayOf()),
        Original("无法解析.txt", "text/plain", "file", byteArrayOf(0, -1, -128)),
        Original("误报类型.png", "image/png", "image", byteArrayOf(0, -1, -128)),
        Original("未知类型.png", "application/vnd.card.fixture", "file", byteArrayOf(-33, 0, 12))
    )

    internal fun arbitraryOriginals(): List<Original> {
        val random = Random(0xca4d)
        return List(32) { index ->
            val suffix = random.nextInt().toUInt().toString(16)
            val name = "原件 $index <&>.x$suffix"
            val mime = if (index % 2 == 0) "application/vnd.card.fixture.$suffix" else "application/octet-stream"
            val size = if (index == 31) 65_537 else random.nextInt(2049)
            Original(name, mime, "file", random.nextBytes(size))
        }
    }

    internal fun idFor(index: Int): String = index.toString(16).padStart(32, '0')

    @JvmStatic fun main(args: Array<String>) {
        val fixtures = JSONArray()
        for ((index, file) in (knownAndMalformed() + arbitraryOriginals().first()).withIndex()) {
            val id = idFor(index)
            fixtures.put(JSONObject().put("id", id).put("name", file.name).put("mime", file.mime)
                .put("kind", file.kind).put("previewable", file.previewable)
                .put("text", file.text).put("expectedText", file.expectedText)
                .put("source", file.toCard(id)).put("sha256", file.sha256)
                .put("base64", Base64.getEncoder().encodeToString(file.bytes)))
        }
        val output = Path.of(args.single()).toAbsolutePath()
        Files.createDirectories(output.parent)
        Files.writeString(output, fixtures.toString())
        val observed = JSONObject()
        for (host in CardExportRoutes.Host.entries) {
            val menu = CardExportRoutes.menu(host)
            val routes = JSONArray()
            for (i in 0 until menu.length()) {
                val item = menu.getJSONObject(i)
                val route = CardExportRoutes.requireFor(item.getString("format"), host)
                check(route.label == item.getString("label"))
                routes.put(JSONObject().put("id", route.id).put("pipeline", route.pipeline.name.lowercase())
                    .put("view", route.view?.name?.lowercase()))
            }
            observed.put(host.name.lowercase(), routes)
        }
        Files.writeString(output.resolveSibling("export-routes-observed.json"), observed.toString())
    }

    // A one-page document with a single line of text and valid cross-reference offsets.
    private const val pdf = "JVBERi0xLjQKMSAwIG9iago8PCAvVHlwZSAvQ2F0YWxvZyAvUGFnZXMgMiAwIFIgPj4KZW5kb2JqCjIgMCBvYmoKPDwgL1R5cGUgL1BhZ2VzIC9LaWRzIFszIDAgUl0gL0NvdW50IDEgPj4KZW5kb2JqCjMgMCBvYmoKPDwgL1R5cGUgL1BhZ2UgL1BhcmVudCAyIDAgUiAvTWVkaWFCb3ggWzAgMCAyMDAgMTAwXSAvQ29udGVudHMgNCAwIFIgL1Jlc291cmNlcyA8PCAvRm9udCA8PCAvRjEgNSAwIFIgPj4gPj4gPj4KZW5kb2JqCjQgMCBvYmoKPDwgL0xlbmd0aCAzOCA+PgpzdHJlYW0KQlQgL0YxIDEyIFRmIDEwIDQwIFRkIChDQVJELVBERikgVGogRVQKZW5kc3RyZWFtCmVuZG9iago1IDAgb2JqCjw8IC9UeXBlIC9Gb250IC9TdWJ0eXBlIC9UeXBlMSAvQmFzZUZvbnQgL0hlbHZldGljYSA+PgplbmRvYmoKeHJlZgowIDYKMDAwMDAwMDAwMCA2NTUzNSBmIAowMDAwMDAwMDA5IDAwMDAwIG4gCjAwMDAwMDAwNTggMDAwMDAgbiAKMDAwMDAwMDExNSAwMDAwMCBuIAowMDAwMDAwMjQxIDAwMDAwIG4gCjAwMDAwMDAzMjkgMDAwMDAgbiAKdHJhaWxlcgo8PCAvU2l6ZSA2IC9Sb290IDEgMCBSID4+CnN0YXJ0eHJlZgozOTkKJSVFT0YK"
}
