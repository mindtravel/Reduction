package com.mindtravel.reduction.plugin.standard.cards.privacy

import com.mindtravel.reduction.plugin.standard.cards.format.CardArchive
import com.mindtravel.reduction.plugin.standard.cards.format.privacy.CardPrivacyAttachments

import com.mindtravel.reduction.plugin.standard.cards.format.CardAssetReferences
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import java.io.File
import java.io.InputStream
import org.jsoup.Jsoup

private const val INERT_ELEMENTS = "template,script,style,title,textarea,noscript,iframe,noembed,noframes,plaintext,xmp,select"

/** Only resource attributes address originals. Visible code and quotes can contain media: as plain text. */
fun authoredAttachmentAddresses(source: String): List<String> {
    // Encoded, relative and control-separated addresses need the shared resource parser.
    val doc = Jsoup.parse(CardDocument.from(source))
    doc.select(INERT_ELEMENTS).remove()
    return doc.select("img,audio,video,source,a").mapNotNull { element ->
        CardAssetReferences.mediaAddress(element) ?: element.attr("data-attachment").ifEmpty {
            element.attr(if (element.normalName() == "a") "href" else "src")
        }.takeIf { it.isNotEmpty() }
    }
}

interface CardExportSource {
    /** Hold the source library transaction through revalidation and the final publication action. */
    fun <T> commitPublicExport(snapshot: PublicExportSnapshot, publish: () -> T): T
    fun exportId(reference: String): String
    fun requireShareable(name: String)
    fun document(name: String): String?
    fun mediaIn(body: String): List<String>
    fun mediaFile(id: String): File?
    fun listAttachments(card: String): List<AttachmentRef>
    fun openOriginal(id: AttachmentId): InputStream
    fun heldFile(name: String): File?
    fun heldMediaType(name: String): String? = null
}

fun List<AttachmentRef>.attachmentsForExport(body: String, redacted: Boolean): List<AttachmentRef> {
    if (!redacted) return this
    val visible = PublicCardPrivacy.mediaReferenceFilter(body)
    return filter { visible(it.id.value) }
}

class PublicExportSnapshot internal constructor(
    private val owner: CardExportSource,
    val name: String,
    val body: String,
    val attachments: List<AttachmentRef>,
    private val staged: Set<AttachmentRef>,
    private val recheck: () -> Unit
) {
    private val mountedIds by lazy { attachments.mapTo(mutableSetOf()) { it.id.value } }
    private val visibleMedia by lazy { PublicCardPrivacy.mediaReferenceFilter(body) }

    /** Only historical inline media can have visible original bytes without a card attachment row. */
    fun <T> readVisibleMedia(path: String, read: (String) -> T?): T? {
        val id = path.removePrefix("file/")
        if (!CardArchive.isStandardAttachmentId(id) || !visibleMedia(id)) return null
        if (id !in mountedIds && !(path == id && id.startsWith('m'))) return null
        return read(path)
    }

    fun requireCurrent() = recheck()

    /** The original source owns the commit, so a caller cannot accidentally lock a different library. */
    fun <T> publish(action: () -> T): T = owner.commitPublicExport(this, action)

    fun archiveAttachments(
        openOriginal: (AttachmentId) -> InputStream,
        openStaged: (AttachmentRef) -> InputStream = { openOriginal(it.id) }
    ): List<CardArchive.Attachment> = attachments.map { ref ->
        CardArchive.Attachment(ref.id.value, ref.filename, ref.mediaType, ref.content.value) {
            if (ref in staged) openStaged(ref) else openOriginal(ref.id)
        }
    }
}

fun CardExportSource.publicExportSnapshot(
    reference: String,
    project: (String) -> String,
    title: (String) -> String = { reference },
    draft: (String, String) -> String = { _, saved -> saved },
    staged: (List<AttachmentRef>, String) -> List<AttachmentRef> = { _, _ -> emptyList() }
): PublicExportSnapshot = projectedSnapshot(reference, project, title, draft, staged, false, ::requireShareable)

/** A desktop confirmation belongs to exactly this projection. Never persist it on the source. */
fun CardExportSource.confirmPrivateJpgSnapshot(
    reference: String,
    project: (String) -> String,
    draft: (String, String) -> String,
    staged: (List<AttachmentRef>, String) -> List<AttachmentRef>,
    checkBinding: (String) -> Unit,
    confirm: () -> Boolean
): PublicExportSnapshot? {
    val snapshot = projectedSnapshot(reference, project, { "card" }, draft, staged, true, checkBinding)
    if (!confirm()) return null
    snapshot.requireCurrent()
    return snapshot
}

private fun CardExportSource.projectedSnapshot(
    reference: String,
    project: (String) -> String,
    title: (String) -> String,
    draft: (String, String) -> String,
    staged: (List<AttachmentRef>, String) -> List<AttachmentRef>,
    anonymous: Boolean,
    checkBinding: (String) -> Unit
): PublicExportSnapshot {
    val id = exportId(reference)
    checkBinding(id)
    val saved = requireNotNull(document(id)) { "卡片不存在" }
    val text = draft(id, saved)
    val refs = listAttachments(id).toList()
    val authoredStaged = staged(refs, text).toList()
    val originalHashes = (refs + authoredStaged).associate { it.id.value to it.content.value }
    fun publicBody(): String = CardPrivacyAttachments.project(text, project(text),
        markdown = !Regex("""^\s*(?:<!doctype\s+html\b|<html\b)""", RegexOption.IGNORE_CASE).containsMatchIn(text),
        originalHashes = originalHashes)
    val body = publicBody()
    val stagedRefs = staged(refs, body).toList()
    val redacted = anonymous || body != text
    return PublicExportSnapshot(this, if (redacted) "card" else title(id), body,
        (refs + stagedRefs).attachmentsForExport(body, redacted), stagedRefs.toSet()) {
        check(publicBody() == body) { "公开导出的隐私规则已变化，请重试" }
        check(document(id) == saved && draft(id, saved) == text &&
            listAttachments(id) == refs && staged(refs, text) == authoredStaged && staged(refs, body) == stagedRefs) { "卡片或附件已变化，请重新导出" }
        checkBinding(id)
    }
}
