package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.data.storage.library.lifecycleRevision
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.attachmentType
import com.mindtravel.reduction.plugin.standard.cards.format.CardArchive
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicExportSnapshot
import com.mindtravel.reduction.plugin.standard.cards.privacy.confirmPrivateJpgSnapshot
import com.mindtravel.reduction.plugin.standard.cards.privacy.publicExportSnapshot
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

sealed interface CardExportResult {
    data object Private : CardExportResult
    data object Cancelled : CardExportResult
    data class Saved(val file: File, val copied: Boolean) : CardExportResult
}

open class CardFileOperations(
    private val cards: CardRepository,
    private val exports: File,
    private val privacy: PublicCardPrivacy,
    private val host: CardExportRoutes.Host,
    private val runCardScript: (String, JSONObject) -> String,
    private val localPath: (String) -> File,
    private val copyExport: (File, Boolean) -> Boolean,
    private val slicer: CardPageSlicer
) : CardFileAccess {
    private val exportDirectory by lazy { exports.toPath().toRealPath(java.nio.file.LinkOption.NOFOLLOW_LINKS) }

    private val drafts = ConcurrentHashMap<String, Pair<String, String>>()

    private fun draftId(reference: String): String? {
        return try {
            val linked = cards.resolveLink(reference).ifEmpty { return null }
            if (linked == reference) return linked
            // A reused title can mean either today's card or the card named by an old link.
            val current = cards.resolve(reference)?.id?.value
            linked.takeIf { current == null || current == linked }
        } catch (_: IllegalArgumentException) {
            null // Multiple current cards have this title.
        }
    }

    fun draft(args: JSONArray): Boolean = synchronized(cards) {
        val id = draftId(args.getString(0)) ?: return@synchronized false
        drafts[id] = args.getString(1) to args.getString(2)
        true
    }

    fun pending(name: String, saved: String): Boolean = drafts[name]?.let { it.first == saved && it.second != saved } == true

    /** Cards whose editor draft differs from the saved baseline held by the host. */
    fun pendingDrafts(): List<String> = synchronized(cards) {
        drafts.entries.filter { it.value.first != it.value.second }.map { it.key }.sorted()
    }

    fun clearCommittedDraft(cardId: String, revision: String, text: String) {
        val draft = drafts[cardId] ?: return
        if (draft.second == text && cards.resolve(cardId)?.lifecycleRevision() == revision) {
            drafts.remove(cardId, draft)
        }
    }

    private fun metadata(ref: AttachmentRef, key: String = ref.id.value, size: Long = cards.originalCopy(ref).length()): JSONObject =
        JSONObject().put("id",key).put("name",ref.filename).put("type",ref.mediaType)
            .put("size",size).put("sha256",ref.content.value)

    fun attachedFile(id: String): Pair<File, JSONObject>? =
        cards.previewAttachment(id)?.let { ref -> cards.originalCopy(ref) to metadata(ref) }

    private fun draftedOriginals(refs: List<AttachmentRef>, body: String): List<AttachmentRef> {
        val known = refs.map { it.id.value }.toSet()
        return cards.embeddedFileIds(body).filterNot(known::contains).mapNotNull(cards::stagedAttachment)
    }

    private fun draftText(id: String, saved: String): String = drafts[id]?.takeIf { it.first == saved }?.second ?: saved

    private fun attachments(refs: List<AttachmentRef>, body: String): JSONArray {
        val embedded = cards.mediaIn(body).toSet()
        val items = refs.map { ref ->
            val key = ref.id.value
            JSONObject().put("metadata",metadata(ref,key)).put("path",cards.originalCopy(ref).absolutePath)
        }.toMutableList()
        // A preview can refer to a local, unsaved media draft.
        val keys = items.map { it.getJSONObject("metadata").getString("id") }.toSet()
        for (key in embedded - keys) {
            val file = requireNotNull(cards.mediaFile(key)) { "附件缺失：$key" }
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            val meta = JSONObject().put("id",key).put("name",key).put("size",file.length()).put("type",attachmentType(key))
                .put("sha256",digest.joinToString("") { "%02x".format(it) })
            items += JSONObject().put("metadata",meta).put("path",file.absolutePath)
        }
        return JSONArray(items)
    }

    override fun preview(name: String, source: String, page: Int, author: Boolean): Pair<ChatImage,Int> {
        val id = cards.exportId(name)
        val snapshot = if (author) null else cards.publicExportSnapshot(id, privacy::project, cards::pathOf,
            draft = { _, _ -> source }, staged = ::draftedOriginals)
        val body = snapshot?.body ?: source
        val refs = snapshot?.attachments ?: cards.listAttachments(id).let { it + draftedOriginals(it, body) }
        val dir = Files.createTempDirectory("card-preview-").toFile()
        try {
            val request = JSONObject().put("action","preview").put("format","png").put("author",author)
                .put("name",snapshot?.name ?: cards.pathOf(id)).put("text",body).put("exports",dir)
                .put("attachments",attachments(refs,body))
            val path = JSONArray("[" + runCardScript("files.py",request) + "]").getString(0)
            return exportedPage(File(path),page).also {
                snapshot?.requireCurrent()
            }
        } finally { dir.deleteRecursively() }
    }

    override fun exportedPage(file: File, page: Int): Pair<ChatImage, Int> = cardPngPage(file, page, slicer)

    private fun publicFile(id: String, format: String, commit: CardCommit?): File {
        val route = CardExportRoutes.requireFor(format, host)
        val snapshot = cards.publicExportSnapshot(id, privacy::project, cards::pathOf, ::draftText, ::draftedOriginals)
        return publish(route, snapshot) { commit?.check(id) }
    }

    private fun copyPublic(id: String, format: String, commit: CardCommit?): CardExportResult.Saved {
        val file = publicFile(id, format, commit)
        commit?.check(id)
        return deliver(file, commit != null)
    }

    private fun deliver(file: File, published: Boolean): CardExportResult.Saved {
        val copied = try { copyExport(file, published) } catch (_: java.io.IOException) { false }
        return CardExportResult.Saved(file, copied)
    }

    fun exportFromDesktop(card: String, format: String, confirmPrivateJpg: (String) -> Boolean): CardExportResult {
        val id = cards.exportId(card)
        if (!cards.privateForSharing(id)) return copyPublic(id, format, null)
        if (format != "jpg") return CardExportResult.Private
        val route = CardExportRoutes.requireFor("jpg", host)
        val scope = cards.cardWriteScope()
        val revision = cards.lifecycleRevision(id)
        val name = cards.pathOf(id)
        val snapshot = cards.confirmPrivateJpgSnapshot(id, privacy::project, ::draftText, ::draftedOriginals,
            checkBinding = { current ->
                check(current == id && cards.cardWriteScope() == scope && cards.privateForSharing(id) &&
                    cards.pathOf(id) == name && cards.lifecycleRevision(id) == revision) { "卡片或隐私设置已变化，请重新导出" }
            }, confirm = { confirmPrivateJpg(name) }) ?: return CardExportResult.Cancelled
        return deliver(publish(route, snapshot), published = true)
    }

    override fun exportToClipboard(card: String, format: String, commit: CardCommit?): Pair<String, Boolean> =
        copyPublic(cards.exportId(card), format, commit).let { it.file.path to it.copied }

    fun tool(settings: WorkspaceDirectoryGrants): ChatTool = tool(settings,null)

    override fun tool(settings: WorkspaceDirectoryGrants, commit: CardCommit?): ChatTool = object : ChatTool {
        override val metadata = CapabilityMetadata(provider = CapabilityProvider.CARD,
            resources = setOf(CapabilityResource.PATHS))
        private var image: ChatImage? = null
        override fun pictures(): List<ChatImage> = listOfNotNull(image).also { image = null }
        override val spec = ToolSpec("card_files", "CARD 电脑端文件工具。挂载原件、列出或读取附件，或导出卡片并返回交付文件的绝对路径。", listOf(
            ToolParam("action", "操作", choices=listOf("import","list","read","export")),
            ToolParam("card", "现有卡片全名"),
            ToolParam("path", "导入文件的绝对路径（位于已授权目录）", false),
            ToolParam("id", "读取附件时传 list 返回的 ID", false),
            ToolParam("format", "导出格式", false, CardExportRoutes.formats(host))
        ))
        override fun execute(argumentsJson: String): String {
            image = null
            val args = JSONObject(argumentsJson)
            val name = cards.idOf(args.getString("card")).value
            val action = args.getString("action")
            if(action=="import")cards.agentEditable(name)
            if (action == "export") {
                return JSONObject.quote(publicFile(name, args.getString("format"), commit).path)
            }
            val saved = cards.document(name) ?: error("卡片不存在")
            val text = draftText(name, saved)
            if (action == "import") {
                check(!cards.isProgramCard(name)) { "程序生成的卡片只读" }
                val raw = args.getString("path")
                val path = localPath(raw)
                require(path.isAbsolute)
                val real = path.toPath().toRealPath()
                // A managed workspace already authorized this exact file through its live policy (the
                // commit's source). Only the unmanaged card tool still falls back to the settings list.
                if (commit != null) commit.requireSource(real.toFile())
                else require(settings.agentDirectories.any { real.startsWith(localPath(it.path.replace("~/", System.getProperty("user.home") + "/")).canonicalFile.toPath()) }) { "文件在授权目录之外" }
                require(real.toFile().isFile)
                return java.nio.channels.FileChannel.open(real,java.nio.file.StandardOpenOption.READ,java.nio.file.LinkOption.NOFOLLOW_LINKS).use { channel ->
                    val input = java.nio.channels.Channels.newInputStream(channel)
                    val ref = commit.edit(cards,name) {
                        cards.attach(name,real.fileName.toString(),attachmentType(real.fileName.toString()),input)
                    }
                    metadata(ref,size=channel.position()).toString()
                }
            }
            val refs = cards.listAttachments(name)
            val request = JSONObject().put("action",action).put("name",cards.pathOf(name)).put("text",text)
                .put("id",args.optString("id")).put("attachments",attachments(refs + draftedOriginals(refs, text),text))
            val result = runCardScript("files.py", request)
            if (action == "read") {
                val id = args.getString("id")
                val blob = if (Regex("[0-9a-f]{32}").matches(id))
                    cards.listAttachments(name).singleOrNull { it.id.value == id }?.let(cards::originalCopy) else cards.mediaFile(id)
                val meta = runCatching { JSONObject(result).optJSONObject("original") }.getOrNull()
                if (meta?.optString("type") in setOf("image/jpeg","image/png","image/webp","image/gif") &&
                    blob != null && blob.isFile && blob.length() <= 8_000_000) {
                    image = ChatImage(meta!!.getString("name"), meta.getString("type"),
                        Base64.getEncoder().encodeToString(blob.readBytes()))
                }
            }
            return result
        }
    }

    private fun archiveAttachments(snapshot: PublicExportSnapshot): List<CardArchive.Attachment> {
        val mounted = snapshot.archiveAttachments(cards::openOriginal) { ref -> cards.originalCopy(ref).inputStream() }
        val embedded = cards.mediaIn(snapshot.body).toSet() - mounted.map(CardArchive.Attachment::id).toSet()
        // A desktop export can use an editor draft whose new media has yet to be attached to the card.
        return mounted + embedded.map { key ->
            CardArchive.Attachment(key, key, attachmentType(key), cards.attachment(key)?.content?.value) {
                requireNotNull(cards.mediaFile(key)) { "附件缺失：$key" }.inputStream()
            }
        }
    }

    private fun renderExport(request: JSONObject, staging: Path): Path {
        val value = runCardScript("files.py", request.put("exports", staging.toString()))
        val rendered = File(JSONArray("[$value]").getString(0)).toPath().toRealPath()
        check(rendered.parent == staging && Files.isRegularFile(rendered, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            "导出文件位于暂存目录之外"
        }
        return rendered
    }

    private fun stagedExport(route: CardExportRoutes.Route, snapshot: PublicExportSnapshot, staging: Path): Path {
        val request = JSONObject().put("action","export").put("name",snapshot.name).put("text",snapshot.body).put("format",route.id)
        if (route.pipeline == CardExportRoutes.Pipeline.VISUAL) {
            return renderExport(request.put("attachments", attachments(snapshot.attachments, snapshot.body)), staging)
        }
        if (route.pipeline == CardExportRoutes.Pipeline.HTML) {
            val section = run {
                val sections = Jsoup.parse(snapshot.body).select("section[data-slides]")
                require(sections.size == 1) {
                    if (sections.isEmpty()) "这张卡没有演示附件，不能导出 HTML" else "这张卡有多个演示附件，不能直接导出 HTML"
                }
                sections.single()
            }
            val asset = section.selectFirst("a[data-asset]")?.attr("data-asset").orEmpty()
            val storeId = asset.removePrefix("a_").takeIf { asset.startsWith("a_") && it.isNotEmpty() }
            val ref = storeId?.let { id -> snapshot.attachments.singleOrNull { it.id.value == id } }
                ?: throw IllegalArgumentException("演示附件不在可公开的原件中")
            val changes = section.attr("data-changes").ifBlank { "[]" }.let(::JSONArray)
            return renderExport(request.put("attachments", attachments(listOf(ref), snapshot.body))
                .put("slide", JSONObject().put("id", ref.id.value).put("changes", changes)), staging)
        }
        val archive = archiveAttachments(snapshot)
        if (route.pipeline == CardExportRoutes.Pipeline.ARCHIVE) {
            val paths = archive.associate { it.id to CardArchive.attachmentPath(it) }
            val pdfAttachments = attachments(snapshot.attachments, snapshot.body)
            for (index in 0 until pdfAttachments.length()) {
                val metadata = pdfAttachments.getJSONObject(index).getJSONObject("metadata")
                paths[metadata.getString("id")]?.let { metadata.put("archive", it) }
            }
            val pdf = renderExport(request.put("format", "pdf").put("attachments", pdfAttachments), staging)
            val cleaned = request.getString("name").replace(Regex("""[\\/:*?"<>|\p{Cc}]"""), "_")
            val title = cleaned.codePoints().limit(100).toArray().let { String(it, 0, it.size) }.ifEmpty { "card" }
            val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
            val path = staging.resolve("$title-$suffix.zip")
            Files.newOutputStream(path, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE).use { output ->
                Files.newInputStream(pdf).use { CardArchive.writePdf(it, archive, output) }
            }
            return path
        }
        check(route.pipeline == CardExportRoutes.Pipeline.MARKDOWN)
        val assets = JSONArray(archive.map { attachment ->
            JSONObject().put("id", attachment.id).put("name", attachment.name).put("path", CardArchive.markdownAssetPath(attachment))
        })
        val markdown = renderExport(request.put("markdownAssets", assets), staging)
        if (archive.isEmpty()) return markdown
        val path = markdown.resolveSibling(markdown.fileName.toString().removeSuffix(".md") + ".zip")
        Files.newOutputStream(path, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE).use { output ->
            Files.newInputStream(markdown).use { CardArchive.writeMarkdown(it, archive, output) }
        }
        return path
    }

    private fun publish(route: CardExportRoutes.Route, snapshot: PublicExportSnapshot, checkPolicy: () -> Unit = {}): File {
        check(exports.isDirectory || exports.mkdirs() || exports.isDirectory) { "无法建立导出目录" }
        check(exports.toPath().toRealPath() == exportDirectory) { "导出目录绑定已变化" }
        val staging = Files.createTempDirectory(exportDirectory.parent,".card-export-").toRealPath()
        try {
            val rendered = stagedExport(route, snapshot, staging)
            val target = File(exports,rendered.fileName.toString())
            snapshot.publish {
                checkPolicy()
                check(target.toPath().parent.toRealPath() == exportDirectory) { "导出目录绑定已变化" }
                Files.move(rendered, target.toPath())
            }
            return target
        } finally {
            Files.walk(staging).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(java.nio.file.Files::deleteIfExists)
            }
        }
    }
}
