package com.mindtravel.reduction.plugin.standard.cards.format


import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The shared layout and integrity checks for a CARD archive. Hosts publish it only after it is complete. */
object CardArchive {
    private val standardId = Regex("""[0-9a-f]{32}|m[0-9a-f]{12}\.[a-z0-9]{2,5}""")

    fun isStandardAttachmentId(id: String): Boolean = standardId.matches(id)
    private val windowsReserved = Regex("""(?:CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])""", RegexOption.IGNORE_CASE)
    private val windowsSpecial = Regex("""[<>:"|?*]""")

    class Attachment(
        val id: String,
        val name: String,
        val type: String,
        val expectedSha256: String?,
        internal val open: () -> InputStream
    ) {
        init {
            require(id.isNotBlank() && id.none(Char::isISOControl)) { "附件 ID 无效" }
            require(name.isNotBlank() && name !in setOf(".", "..") &&
                name.none { it == '/' || it == '\\' || it.isISOControl() }) { "附件文件名无效" }
        }
    }

    fun markdownAssetPath(attachment: Attachment): String = entryPath("assets", attachment)

    /** The relative path a PDF link must use so it keeps working after the ZIP is extracted. */
    fun attachmentPath(attachment: Attachment): String = entryPath("attachments", attachment)

    fun writePdf(document: InputStream, attachments: List<Attachment>, output: OutputStream) =
        write("card.pdf", document, "attachments", attachments, output)

    fun writeMarkdown(body: InputStream, attachments: List<Attachment>, output: OutputStream) =
        write("card.md", body, "assets", attachments, output)

    private fun entryPath(folder: String, attachment: Attachment): String {
        val id = attachment.id
        val directory = if (standardId.matches(id)) id else "id-" + MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).hex()
        val leaf = attachment.name.replace(windowsSpecial, "_").trimEnd(' ', '.').ifEmpty { "attachment" }
        val portableName = if (windowsReserved.matches(leaf.substringBefore('.').trimEnd())) "_$leaf" else leaf
        return "$folder/$directory/$portableName"
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private fun write(
        documentName: String,
        body: InputStream,
        folder: String,
        attachments: List<Attachment>,
        output: OutputStream
    ) {
        require(attachments.map(Attachment::id).toSet().size == attachments.size) { "附件 ID 重复" }
        ZipOutputStream(output).use { archive ->
            archive.putNextEntry(ZipEntry(documentName))
            body.copyTo(archive)
            archive.closeEntry()
            val manifest = JSONArray()
            for (attachment in attachments) {
                val path = entryPath(folder, attachment)
                val digest = MessageDigest.getInstance("SHA-256")
                val size: Long
                val sha256: String
                try {
                    archive.putNextEntry(ZipEntry(path))
                    size = DigestInputStream(attachment.open(), digest).use { it.copyTo(archive) }
                    sha256 = digest.digest().hex()
                    check(attachment.expectedSha256 == null || sha256 == attachment.expectedSha256)
                    archive.closeEntry()
                } catch (failure: Exception) {
                    throw IOException("附件缺失或校验失败：" + attachment.name, failure)
                }
                manifest.put(JSONObject().put("id", attachment.id).put("name", attachment.name)
                    .put("type", attachment.type).put("path", path).put("size", size).put("sha256", sha256))
            }
            archive.putNextEntry(ZipEntry("manifest.json"))
            archive.write(manifest.toString().toByteArray())
            archive.closeEntry()
        }
    }
}
