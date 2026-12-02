package com.mindtravel.reduction.runtime.workspace

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** Identity, size and digest checks for a paper stored with a workspace ticket. */
object PaperOriginal {
    private val id = Regex("""(?:(?:\d{2}(?:0[1-9]|1[0-2]))\.\d{4,5}|[a-z][A-Za-z.-]*/\d{2}(?:0[1-9]|1[0-2])\d{3})(?:v[1-9]\d*)?""")
    const val MAX_BYTES = 20 * 1024 * 1024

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

    fun versioned(identifier: String) = revision.containsMatchIn(identifier)


    fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun checkedPdf(bytes: ByteArray): ByteArray {
        require(bytes.size in 5..MAX_BYTES && bytes.copyOfRange(0,5).decodeToString()=="%PDF-") { "响应不是受支持大小的 PDF 原文" }
        return bytes
    }

    fun readOriginal(path: Path): ByteArray =
        Files.newInputStream(path).use { checkedPdf(it.readNBytes(MAX_BYTES+1)) }


    fun cardName(identifier: String) = "arXiv " + identify(identifier).replace('/', '-')

    fun verifiedOriginal(file: Path, checksum: String): ByteArray = readOriginal(file).also {
        require(sha(it) == checksum) { "PDF 内容已变化，请重新核对原文" }
    }
}
