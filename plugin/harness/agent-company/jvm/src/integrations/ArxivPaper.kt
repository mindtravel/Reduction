package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.feature.chat.data.CardDocument
import com.mindtravel.reduction.feature.chat.data.CardRepository
import com.mindtravel.reduction.personal.*
import org.jsoup.Jsoup
import okhttp3.OkHttpClient
import okhttp3.Request
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal object ArxivPaper {
    private val id = Regex("""(?:(?:\d{2}(?:0[1-9]|1[0-2]))\.\d{4,5}|[a-z][A-Za-z.-]*/\d{2}(?:0[1-9]|1[0-2])\d{3})(?:v[1-9]\d*)?""")
    private const val MAX_BYTES = 20 * 1024 * 1024
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    fun identify(input: String): String {
        val value = input.trim()
        val identifier = when {
            value.startsWith("https://arxiv.org/abs/") -> value.removePrefix("https://arxiv.org/abs/")
            value.startsWith("https://arxiv.org/pdf/") -> value.removePrefix("https://arxiv.org/pdf/").removeSuffix(".pdf")
            else -> value.removePrefix("arXiv:")
        }
        require(identifier.length <= 90 && id.matches(identifier)) { "请输入 arXiv 编号或官方摘要、PDF 链接" }
        return identifier
    }

    private val revision = Regex("""v[1-9]\d*$""")
    private val revisionLabel = Regex("""\[v([1-9]\d*)]""")

    fun versioned(identifier: String) = revision.containsMatchIn(identifier)

    internal fun latestFromAbstract(identifier: String, page: org.jsoup.nodes.Document): String {
        check(page.selectFirst("meta[name=citation_arxiv_id]")?.attr("content") == identifier) { "arXiv 摘要页编号不匹配" }
        val latest = page.select(".submission-history strong").mapNotNull {
            revisionLabel.matchEntire(it.text())?.groupValues?.get(1)?.toIntOrNull()
        }.maxOrNull() ?: error("arXiv 摘要页没有可确认的版本记录")
        return "${identifier}v$latest"
    }

    fun pin(input: String, cancellation: CancelSignal = CancelSignal()): String {
        val identifier = identify(input)
        cancellation.ensureActive()
        if (versioned(identifier)) return identifier
        val source = "https://arxiv.org/abs/$identifier"
        val page = remote(source, "text/html", 512 * 1024, cancellation, 20)
            .inputStream().use { Jsoup.parse(it, null, source) }
        return latestFromAbstract(identifier,page)
    }

    fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun checkedPdf(bytes: ByteArray): ByteArray {
        require(bytes.size in 5..MAX_BYTES && bytes.copyOfRange(0,5).decodeToString()=="%PDF-") { "响应不是受支持大小的 PDF 原文" }
        return bytes
    }

    private fun readOriginal(path: Path): ByteArray =
        Files.newInputStream(path).use { checkedPdf(it.readNBytes(MAX_BYTES+1)) }

    fun fetch(identifier: String, dir: Path, cancellation: CancelSignal = CancelSignal()): String {
        val source = "https://arxiv.org/pdf/" + identify(identifier)
        cancellation.ensureActive()
        Files.createDirectories(dir)
        val file = dir.resolve("original.pdf")
        if (Files.isRegularFile(file)) return sha(readOriginal(file))
        val bytes = checkedPdf(remote(source, "application/pdf", MAX_BYTES, cancellation))
        val tmp = Files.createTempFile(dir, ".arxiv-", ".tmp")
        try {
            Files.write(tmp, bytes)
            cancellation.ensureActive()
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE)
        } finally { Files.deleteIfExists(tmp) }
        return sha(bytes)
    }

    private fun remote(url: String, accept: String, maxBytes: Int, cancellation: CancelSignal,
        deadlineSeconds: Long? = null): ByteArray {
        cancellation.ensureActive()
        val call = client.newCall(Request.Builder().url(url).header("Accept", accept).build())
        if (deadlineSeconds != null) call.timeout().timeout(deadlineSeconds, TimeUnit.SECONDS)
        return cancellation.onCancel(call::cancel).use {
            call.execute().use { response ->
                if (response.code != 200) throw com.mindtravel.reduction.core.HttpStatusException(response.code, "arXiv 返回 HTTP ${response.code}")
                val bytes = requireNotNull(response.body).byteStream().readNBytes(maxBytes + 1)
                require(bytes.size <= maxBytes) { "arXiv 返回的内容过长" }
                bytes
            }
        }
    }

    fun cardName(identifier: String) = "arXiv " + identify(identifier).replace('/', '-')

    fun verifiedOriginal(file: Path, checksum: String): ByteArray = readOriginal(file).also {
        require(sha(it) == checksum) { "PDF 内容已变化，请重新核对原文" }
    }

    fun approve(cards: CardRepository, identifier: String, file: Path, checksum: String): String {
        val name = cardName(identifier)
        val bytes = verifiedOriginal(file,checksum)
        val media = "m" + checksum.take(12) + ".pdf"
        val source = "https://arxiv.org/pdf/$identifier"
        val doc = Jsoup.parse(CardDocument.fromMarkdown("# arXiv $identifier\n\n[原文 PDF]($source)"))
        doc.outputSettings().prettyPrint(false)
        doc.body().appendElement("figure").appendElement("img")
            .attr("data-attachment", "media:$media").attr("alt", name)
        val html = doc.outerHtml()
        val id = cards.cardTransaction {
            val receipt = "published-paper/" + identifier + "/" + checksum
            meta(receipt)?.let { previous ->
                val id = CardId(previous)
                check(card(id)?.document == html) { "已保存的卡片有新改动，请在个人库中查看" }
                return@cardTransaction id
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
