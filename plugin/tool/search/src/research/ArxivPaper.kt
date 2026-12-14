package com.mindtravel.reduction.plugin.tool.search.research

import com.mindtravel.reduction.runtime.workspace.PaperOriginal

import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardLibrary
import org.jsoup.Jsoup
import okhttp3.OkHttpClient
import okhttp3.Request
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

object ArxivPaper {
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    private val revisionLabel = Regex("""\[v([1-9]\d*)]""")

    fun latestFromAbstract(identifier: String, page: org.jsoup.nodes.Document): String {
        check(page.selectFirst("meta[name=citation_arxiv_id]")?.attr("content") == identifier) { "arXiv 摘要页编号不匹配" }
        val latest = page.select(".submission-history strong").mapNotNull {
            revisionLabel.matchEntire(it.text())?.groupValues?.get(1)?.toIntOrNull()
        }.maxOrNull() ?: error("arXiv 摘要页没有可确认的版本记录")
        return "${identifier}v$latest"
    }

    fun pin(input: String, cancellation: CancelSignal = CancelSignal()): String {
        val identifier = PaperOriginal.identify(input)
        cancellation.ensureActive()
        if (PaperOriginal.versioned(identifier)) return identifier
        val source = PaperOriginal.abstractUrl(identifier)
        val page = remote(source, "text/html", 512 * 1024, cancellation, 20)
            .inputStream().use { Jsoup.parse(it, null, source) }
        return latestFromAbstract(identifier,page)
    }

    fun download(identifier: String, cancellation: CancelSignal = CancelSignal()): ByteArray {
        val source = PaperOriginal.pdfUrl(PaperOriginal.identify(identifier))
        return PaperOriginal.checkedPdf(remote(source, "application/pdf", PaperOriginal.MAX_BYTES, cancellation))
    }

    fun fetch(identifier: String, dir: Path, cancellation: CancelSignal = CancelSignal()): String {
        PaperOriginal.identify(identifier)
        cancellation.ensureActive()
        Files.createDirectories(dir)
        val file = dir.resolve("original.pdf")
        if (Files.isRegularFile(file)) return PaperOriginal.sha(PaperOriginal.readOriginal(file))
        val bytes = download(identifier, cancellation)
        val tmp = Files.createTempFile(dir, ".arxiv-", ".tmp")
        try {
            Files.write(tmp, bytes)
            cancellation.ensureActive()
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE)
        } finally { Files.deleteIfExists(tmp) }
        return PaperOriginal.sha(bytes)
    }

    private fun remote(url: String, accept: String, maxBytes: Int, cancellation: CancelSignal,
        deadlineSeconds: Long? = null): ByteArray {
        cancellation.ensureActive()
        val call = client.newCall(Request.Builder().url(url).header("Accept", accept).build())
        if (deadlineSeconds != null) call.timeout().timeout(deadlineSeconds, TimeUnit.SECONDS)
        return cancellation.onCancel(call::cancel).use {
            call.execute().use { response ->
                if (response.code != 200) throw com.mindtravel.reduction.runtime.api.HttpStatusException(response.code, "arXiv 返回 HTTP ${response.code}")
                val bytes = requireNotNull(response.body).byteStream().readNBytes(maxBytes + 1)
                require(bytes.size <= maxBytes) { "arXiv 返回的内容过长" }
                bytes
            }
        }
    }

    fun approve(cards: WorkspaceCardLibrary, identifier: String, file: Path, checksum: String): String {
        val name = PaperOriginal.cardName(identifier)
        val bytes = PaperOriginal.verifiedOriginal(file,checksum)
        val media = "m" + checksum.take(12) + ".pdf"
        val source = PaperOriginal.pdfUrl(identifier)
        val doc = Jsoup.parse(cards.documentFromMarkdown("# arXiv $identifier\n\n[原文 PDF]($source)"))
        doc.outputSettings().prettyPrint(false)
        doc.body().appendElement("figure").appendElement("img")
            .attr("data-attachment", "media:$media").attr("alt", name)
        val html = doc.outerHtml()
        val id = cards.withCardTransaction {
            val receipt = "published-paper/" + identifier + "/" + checksum
            meta(receipt)?.let { previous ->
                val id = CardId(previous)
                check(card(id)?.document == html) { "已保存的卡片有新改动，请在个人库中查看" }
                return@withCardTransaction id
            }
            val hash = bytes.inputStream().use(::putBlob)
            check(hash.value == checksum)
            val row = Card(CardId.new(), name, document = html, updatedAt = System.currentTimeMillis(),
                attachments = listOf(AttachmentRef(AttachmentId(media), identifier.substringAfterLast('/') + ".pdf", "application/pdf", hash)))
            put(row)
            setMeta(receipt, row.id.value)
            row.id
        }
        return id.value
    }
}
