package com.mindtravel.reduction.plugin.standard.cards

import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.runtime.api.card.CardLinks
import com.mindtravel.reduction.runtime.api.card.CardNames
import com.mindtravel.reduction.plugin.standard.cards.format.CardAssetIds
import com.mindtravel.reduction.plugin.standard.cards.format.CardComponents
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument

import com.mindtravel.reduction.plugin.standard.cards.format.CardDeliveryEvidence
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.plugin.standard.cards.format.missingCardDelivery as missingDeclaredCardDelivery
import com.mindtravel.reduction.plugin.standard.cards.privacy.publicExportSnapshot
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.runtime.loading.article.ArticleCards
import com.mindtravel.reduction.runtime.loading.article.ArticleDocument
import com.mindtravel.reduction.runtime.loading.article.ArticleRenderSnapshot
import java.util.Base64

import com.mindtravel.reduction.plugin.standard.cards.privacy.CardExportSource
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicExportSnapshot
import com.mindtravel.reduction.plugin.standard.cards.privacy.authoredAttachmentAddresses
import com.mindtravel.reduction.data.storage.library.CardBatch
import com.mindtravel.reduction.data.storage.library.CardBatchEntry
import com.mindtravel.reduction.data.storage.library.CardBatchId
import com.mindtravel.reduction.data.storage.library.CardLifecycleException
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.PersonalTransaction
import com.mindtravel.reduction.data.storage.library.SharingPolicy
import com.mindtravel.reduction.data.storage.library.lifecycleRevision
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID

val Card.path: String get() = listOf(folder, title).filter(String::isNotEmpty).joinToString("/")
private fun Card.withPath(path: String) = copy(title = path.substringAfterLast('/'), folder = path.substringBeforeLast('/', ""))

class CardRepository(
    internal val store: PersonalStore,
    private val cache: File
) : ArticleCards, CardExportSource, com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardLibrary,
    com.mindtravel.reduction.runtime.loading.tool.ConversationCardAccess {
    override fun normalizeDocument(value: String) = CardDocument.from(value)
    override fun documentFromMarkdown(value: String) = CardDocument.fromMarkdown(value)

    /** [snippet] is about 80 characters around a hit when only the body matched. */
    data class Info(val id: String, val name: String, val purpose: String, val chars: Int, val updatedAt: Long,
                    val label: String? = null, val snippet: String? = null)
    data class OpenedCard(override val name: String, override val text: String) : ArticleDocument
    data class ReadSnapshot(val info: Info, val text: String, val revision: String)
    data class RenameResult(
        val status: String, val cardId: String? = null, val from: String? = null, val to: String? = null,
        val revision: String? = null, val reason: String? = null,
        val existingCardId: String? = null, val existingPath: String? = null, val renamedTo: String? = null
    ) {
        fun toJson(): JSONObject = JSONObject().put("status", status).apply {
            cardId?.let { put("cardId", it) }
            from?.let { put("from", it) }
            to?.let { put("to", it) }
            revision?.let { put("revision", it) }
            reason?.let { put("reason", it) }
            existingCardId?.let { put("existingCardId", it) }
            existingPath?.let { put("existingPath", it) }
            renamedTo?.let { put("renamedTo", it) }
        }
    }
    private data class Generated(val info: Info, val body: String, val source: CardChangeSource? = null)
    private val generated = java.util.concurrent.ConcurrentHashMap<String, Generated>()
    @Volatile var onChange: (String) -> Unit = {}
    // A program-written card has no library identity, so it carries no suggestions.
    val suggestions = CardSuggestions(store) { if (isProgramCard(it)) null else idOf(it) }

    private fun resolve(reference: String, cards: List<Card>): Card? {
        val name = cleanName(reference) ?: return null
        val matches = cards.filter { it.path == name || '/' !in name && it.title == name }
        require(matches.size <= 1) {
            "同名卡片，请选择 ID：" + matches.joinToString("、") { it.path + " [" + it.id.value + "]" }
        }
        return matches.firstOrNull()
    }
    private fun PersonalTransaction.findCard(reference: String): Card? {
        if (reference.isBlank() || reference.length > 256 || reference.any(Char::isISOControl)) return null
        val id = CardId(reference)
        if (hasCardId(id)) return card(id)
        val path = cleanName(reference) ?: return null
        return resolve(path,findByTitle(path.substringAfterLast('/')))
    }
    override fun resolve(reference: String): Card? = store.transaction { findCard(reference) }

    /** A host-checked card operation may commit its receipt and the card in one transaction. */
    fun <T> cardTransaction(action: PersonalTransaction.() -> T): T = store.transaction(action)
    override fun <T> withCardTransaction(action: com.mindtravel.reduction.runtime.api.materials.CardPublishTransaction.() -> T): T = store.withCardTransaction(action)

    override fun <T> commitPublicExport(snapshot: PublicExportSnapshot, publish: () -> T): T = store.writeTransaction {
        // Hold the write lock through revalidation and the file publication so a library write
        // cannot land between the final check and publish(), and the publication runs once.
        snapshot.requireCurrent()
        publish()
    }
    /** Older chat links use a path. Once bound, that link must never select a replacement card. */
    fun resolveLink(reference: String): String {
        if (isProgramCard(reference)) return reference
        if (reference.isBlank() || reference.length > 256 || reference.any(Char::isISOControl)) return ""
        return store.transaction {
            val id = CardId(reference)
            if (hasCardId(id)) return@transaction card(id)?.id?.value.orEmpty()
            val original = meta("card-link:path:" + reference)
            if (original != null) card(CardId(original))?.id?.value.orEmpty()
            else findCard(reference)?.id?.value.orEmpty()
        }
    }

    fun idOf(reference: String): CardId = requireNotNull(resolve(reference)) { "卡片不存在" }.id
    override fun pathOf(reference: String): String = generated[reference]?.info?.name ?: resolve(reference)?.path ?: reference
    override fun isProgramCard(reference: String) = reference == TASK_LEDGER_ID || generated.containsKey(reference)
    /** The current name when [reference] is a name this card had before a rename or move. */
    fun renamedPathOf(reference: String): String? = runCatching {
        val key = cleanName(reference) ?: return@runCatching null
        store.transaction {
            val known = meta("card-link:path:" + key)?.takeIf { it.isNotBlank() }
            if (known != null) {
                val current = runCatching { CardId(known) }.getOrNull()?.let(::card)?.path
                if (current != null && current != key) return@transaction current
            }
            val matches = cards().filter { card ->
                historicalCardPaths(card.id).any { old ->
                    old == key || ('/' !in key && old.substringAfterLast('/') == key)
                }
            }
            matches.singleOrNull()?.path?.takeIf { it != key }
        }
    }.getOrNull()
    override fun exportId(reference: String): String = if (isProgramCard(reference)) reference else idOf(reference).value
    override fun agentEditable(reference: String, creatingDraft: Boolean) =
        WorkflowPromptCards.requireAgentEditable(pathOf(reference), creatingDraft)

    fun publishTaskLedger(document: String, purpose: String) = publish(TASK_LEDGER_ID, document, purpose, "任务账本")
    fun writeProgramCard(name: String, content: String, purpose: String): Boolean {
        publish(requireNotNull(cleanName(name)), content, purpose, null)
        return true
    }
    @Synchronized private fun publish(name: String, body: String, purpose: String, label: String?) {
        if (generated[name]?.let { it.body == body && it.info.purpose == purpose } == true) return
        val source = activeSource.get() ?: CardChangeSource.self()
        generated[name] = Generated(Info(name, name, purpose, body.length, System.currentTimeMillis(), label), body, source)
        notifyChanges(listOf(name))
    }
    fun list(): List<Info> = (store.cardDirectory().map { Info(it.id.value,it.path,it.purpose,it.chars,it.updatedAt) } +
        generated.values.map { it.info }).sortedByDescending { it.updatedAt }

    /**
     * Read-only discovery. An ID or exact name selects that card; keywords match the name, purpose
     * and label, and with [body] also the card's plain text. Name and purpose hits come first.
     */
    fun findCards(query: String, body: Boolean = true): List<Info> {
        val reference = query.trim()
        require(reference.length <= 256 && reference.none { it.isISOControl() && !it.isWhitespace() }) { "卡片查询须为不超过 256 字的关键词或 ID" }
        val directory = list()
        val id = directory.filter { it.id == reference }
        val knownId = reference.isNotEmpty() && reference.none(Char::isISOControl) &&
            store.transaction { hasCardId(CardId(reference)) }
        if (id.isNotEmpty() || knownId || isProgramCard(reference) ||
            reference.matches(Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"))) return id
        val fullName = directory.filter { it.name.equals(reference, ignoreCase = true) || it.label?.equals(reference, ignoreCase = true) == true }
        if (fullName.isNotEmpty()) return fullName
        val title = directory.filter { it.name.substringAfterLast('/').equals(reference, ignoreCase = true) }
        if (title.isNotEmpty()) return title
        val words = CardTextSearch.words(reference)
        if (words.isEmpty()) return if (reference.isEmpty()) directory else emptyList()
        val texts = if (body) plainTexts() else emptyMap()
        data class Hit(val info: Info, val rank: Int)
        return directory.mapNotNull { card ->
            val metadata = CardTextSearch.fold(card.name + " " + card.purpose + " " + card.label.orEmpty())
            val inMetadata = words.map { CardTextSearch.strength(metadata, it) }
            if (inMetadata.all { it > 0 }) return@mapNotNull Hit(card, if (inMetadata.all { it == 2 }) 0 else 1)
            val text = texts[card.id] ?: return@mapNotNull null
            val combined = words.indices.map { i -> maxOf(inMetadata[i], CardTextSearch.strength(text.folded, words[i])) }
            if (combined.any { it == 0 }) return@mapNotNull null
            val at = CardTextSearch.firstHit(text.folded, words)
            Hit(card.copy(snippet = if (at < 0) null else CardTextSearch.snippet(text.plain, at)),
                if (combined.all { it == 2 }) 2 else 3)
        }.sortedBy { it.rank }.map { it.info }
    }

    private class PlainText(val source: String, val plain: String) { val folded = CardTextSearch.fold(plain) }
    // Plain text per card, rebuilt only when that card's stored document changes.
    private val plainCache = java.util.concurrent.ConcurrentHashMap<String, PlainText>()

    private fun plainTexts(): Map<String, PlainText> {
        val seen = HashMap<String, PlainText>()
        store.transaction {
            cardDocuments { id, document ->
                val cached = plainCache[id.value]
                seen[id.value] = if (cached != null && cached.source == document) cached
                    else PlainText(document, CardTextSearch.plainText(document)).also { plainCache[id.value] = it }
            }
        }
        plainCache.keys.retainAll(seen.keys)
        generated.forEach { (key, row) -> seen[key] = PlainText(row.body, CardTextSearch.plainText(row.body)) }
        return seen
    }
    /** Reads the name and body from one card version after discovery selected a stable ID. */
    fun readSnapshot(id: String): ReadSnapshot? = generated[id]?.let { ReadSnapshot(it.info, it.body, generatedRevision(it.body)) }
        ?: store.transaction {
            card(CardId(id))?.let { card ->
                ReadSnapshot(Info(card.id.value, card.path, card.purpose, card.document.length, card.updatedAt),
                    card.document, card.lifecycleRevision())
            }
        }
    fun directoryJson(): String = JSONArray(list().map { card ->
        JSONObject().put("id",card.id).put("name",card.name).put("purpose",card.purpose).put("label",card.label)
            .put("chars",card.chars).put("updatedAt",card.updatedAt).put("locked",isProgramCard(card.id)).put("prompt",false)
    }).toString()

    fun privateRoots(): List<String> = store.sharingPolicy().privateRoots.toList()
    private fun scope(policy: SharingPolicy, id: CardId?, path: String): String {
        return when {
            id in policy.publicCards -> "公开例外"
            id in policy.privateCards || policy.privateRoots.any { path == it || path.startsWith("$it/") } -> "整卡私密"
            path.substringBefore('/') in policy.annotatedRoots -> "可分享，使用隐私标注"
            path.substringBefore('/') in policy.publicRoots -> "直接公开"
            else -> ""
        }
    }
    fun privateForSharing(name: String): Boolean {
        val card = resolve(name)
        return scope(store.sharingPolicy(),card?.id,card?.path ?: name) == "整卡私密"
    }
    override fun articleNames() = list().map { it.name }

    override fun saveTemplate(name: String, markdown: String, purpose: String) =
        save(name, CardDocument.from(markdown), purpose)

    override fun snapshotForArticle(name: String, publicSource: (String) -> String): ArticleRenderSnapshot {
        val route = CardExportRoutes.profile("article")
        require(route.pipeline == CardExportRoutes.Pipeline.VISUAL && route.view == CardExportRoutes.View.STATIC &&
            route.mime == "image/png") { "文章出图需要静态 PNG 路由" }
        val snapshot = publicExportSnapshot(name, publicSource)
        val visible = PublicCardPrivacy.mediaReferenceFilter(snapshot.body)
        val media = LinkedHashMap<String, String>()
        for (ref in snapshot.attachments.filter { visible(it.id.value) }) {
            val bytes = openOriginal(ref.id).use { it.readBytes() }
            check(BlobHash.of(bytes) == ref.content) { "附件内容已变化，请重新出图" }
            media[ref.id.value] = "data:${ref.mediaType};base64," + Base64.getEncoder().encodeToString(bytes)
        }
        return ArticleRenderSnapshot(snapshot.body, media, snapshot::requireCurrent)
    }

    override fun requireShareable(name: String) { require(!privateForSharing(name)) { "这张卡属于私人范围，只能查看作者画面" } }
    fun promptDirectory(): List<String> {
        val policy = store.sharingPolicy()
        return list().filter { it.id != TASK_LEDGER_ID }.sortedWith(compareBy({ !isProgramCard(it.id) },{ it.name })).map {
            val sharing = scope(policy,CardId(it.id),it.name)
            "- " + it.name + " [" + it.id + "]：" + it.purpose.ifBlank { "（没有写用途）" } +
                if (sharing.isEmpty()) "" else "【$sharing】"
        }
    }
    override fun read(name: String): String? = generated[name]?.body ?: resolve(name)?.document
    private data class PointerDirectory(val cardId: String, val source: String, val refs: List<String>)
    @Volatile private var pointerDirectory: PointerDirectory? = null

    @Synchronized
    override fun pointerRef(cardId: String, block: Int): String? {
        if (block <= 0 || isProgramCard(cardId)) return null
        val snapshot = readSnapshot(cardId) ?: return null
        val cached = pointerDirectory
        val directory = if (cached != null && cached.cardId == cardId && cached.source == snapshot.text) cached
        else runCatching {
            val blocks = CardComponents.apply(JSONObject().put("source", CardDocument.from(snapshot.text)).put("cardId", cardId))
                .getJSONArray("blocks")
            PointerDirectory(cardId, snapshot.text, List(blocks.length()) { blocks.getJSONObject(it).getString("ref") })
        }.getOrNull()?.also { pointerDirectory = it } ?: return null
        return directory.refs.getOrNull(block - 1)
    }
    override fun mayRead(reference: String): Boolean = findCards(reference, body = false).isNotEmpty()
    override fun readTools(checkAccess: () -> Unit): List<com.mindtravel.reduction.runtime.loading.tool.ChatTool> =
        com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools({ this }, checkAccess = checkAccess).tools()
    override fun document(name: String): String? = read(name)?.let(CardDocument::from)
    override fun openDocument(name: String): OpenedCard? = generated[name]?.let { OpenedCard(it.info.id, CardDocument.from(it.body)) }
        ?: resolve(name)?.let { OpenedCard(it.id.value, CardDocument.from(it.document)) }
    fun purpose(name: String): String = generated[name]?.info?.purpose ?: resolve(name)?.purpose.orEmpty()
    private fun normalize(text: String) = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().take(MAX_PURPOSE)

    private val pendingChanges = ThreadLocal<MutableSet<String>>()
    private val activeSource = ThreadLocal<CardChangeSource?>()

    private val activeOrigin = ThreadLocal<WriteOrigin?>()

    fun activeChangeSource(): CardChangeSource? = activeSource.get()
    fun activeWriteOrigin(): WriteOrigin? = activeOrigin.get()

    /**
     * Where a write comes from: [from] is the message or task id stamped on new blocks; [userAsked]
     * means the user asked for this change in their own words; [batchKey] collects it into one undo.
     */
    data class WriteOrigin(val from: String? = null, val userAsked: Boolean = false, val batchKey: String? = null)

    /** Scopes every card write inside [work] to one attribution until it returns. */
    fun <T> withChangeSource(source: CardChangeSource?, origin: WriteOrigin? = null, work: () -> T): T {
        val previous = activeSource.get()
        val previousOrigin = activeOrigin.get()
        if (source != null) activeSource.set(source)
        if (origin != null) activeOrigin.set(origin)
        try { return work() } finally {
            if (previous == null) activeSource.remove() else activeSource.set(previous)
            if (previousOrigin == null) activeOrigin.remove() else activeOrigin.set(previousOrigin)
        }
    }

    private fun stampKey(id: String) = "card-stamps:" + id

    private fun blockHash(markup: String) = BlobHash.of(markup.toByteArray(Charsets.UTF_8)).value.take(16)

    private fun PersonalTransaction.stamps(id: CardId): JSONObject =
        meta(stampKey(id.value))?.let { runCatching { JSONObject(it).getJSONObject("blocks") }.getOrNull() } ?: JSONObject()

    /**
     * The one write check and stamp every card change passes. An assistant or organizer may not
     * change or remove a block the user wrote unless the user asked in their own words; a block
     * without a stamp counts as the user's. New blocks are stamped with who, when and from where.
     */
    private fun PersonalTransaction.stampWrite(before: Card?, after: Card) {
        val source = activeSource.get() ?: CardChangeSource.self()
        val origin = activeOrigin.get() ?: WriteOrigin()
        val old = before?.let { CardComponents.blockMarkup(it.document).map(::blockHash) }.orEmpty()
        val next = CardComponents.blockMarkup(after.document).map(::blockHash)
        val stamps = stamps(after.id)
        if (source.kind in AGENT_KINDS && !origin.userAsked) {
            val remaining = next.groupingBy { it }.eachCount().toMutableMap()
            old.forEachIndexed { index, hash ->
                val left = remaining[hash] ?: 0
                if (left > 0) { remaining[hash] = left - 1; return@forEachIndexed }
                val by = stamps.optJSONObject(hash)?.optString("by")
                if (by !in AGENT_KINDS) throw com.mindtravel.reduction.runtime.loading.tool.ToolProblem("protected",
                    "第 ${index + 1} 块是用户写的，只有用户亲口要求才能改；请把建议写进回复，由用户决定")
            }
        }
        val kept = old.toSet()
        val now = System.currentTimeMillis()
        val result = JSONObject()
        for (hash in next) {
            if (result.has(hash)) continue
            val stamp = if (hash in kept) stamps.optJSONObject(hash) else JSONObject().put("by", source.kind)
                .put("at", now).apply { source.label?.let { put("label", it) }; origin.from?.let { put("from", it) } }
            if (stamp != null) result.put(hash, stamp)
        }
        setMeta(stampKey(after.id.value), if (result.length() == 0) null
            else JSONObject().put("revision", after.lifecycleRevision()).put("blocks", result).toString())
        origin.batchKey?.let { recordBatchEntry(it, source, before, after) }
    }

    /** Each block's stamp in directory order, null where the user wrote it; hidden from the card text. */
    private fun PersonalTransaction.blockStamps(row: Card): JSONArray {
        val stamps = stamps(row.id)
        return JSONArray(CardComponents.blockMarkup(row.document).map { stamps.optJSONObject(blockHash(it)) ?: JSONObject.NULL })
    }

    fun blockStamps(cardId: String): JSONArray = store.transaction {
        runCatching { CardId(cardId) }.getOrNull()?.let { card(it) }?.let { blockStamps(it) } ?: JSONArray()
    }

    private fun sourceKey(id: String) = "card-change-source:" + id

    private fun PersonalTransaction.sourceForInTransaction(id: String, revision: String): JSONObject? {
        if (revision.isEmpty() || generated[id] != null) return null
        val record = meta(sourceKey(id))?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() } ?: return null
        if (record.optString("revision") != revision) return null
        val source = record.optJSONObject("source") ?: return null
        return CardChangeSource.fromJson(source)?.toJson()
    }

    /** Writes source metadata in the same personal transaction as the card revision it describes. */
    private fun PersonalTransaction.rememberSource(ids: Iterable<String>, source: CardChangeSource) {
        val sourceJson = source.toJson()
        ids.distinct().forEach { reference ->
            val id = runCatching { CardId(reference) }.getOrNull() ?: return@forEach
            val row = card(id) ?: return@forEach
            if (isProgramCard(id.value) || isProgramCard(row.path)) return@forEach
            setMeta(sourceKey(id.value), JSONObject().put("revision", row.lifecycleRevision())
                .put("source", sourceJson).toString())
        }
    }

    /** Records which device wrote a synced version, before announcing the refreshed cards. */
    fun recordChangeSource(ids: Iterable<String>, source: CardChangeSource) {
        if (ids.none()) return
        store.transaction { rememberSource(ids, source) }
    }

    fun <T> batch(work: () -> T): T {
        if (pendingChanges.get() != null) return work()
        val changed = linkedSetOf<String>()
        pendingChanges.set(changed)
        val result = try { store.writeTransaction { work() } } finally { pendingChanges.remove() }
        notifyChanges(changed)
        return result
    }

    private fun generatedRevision(body: String): String =
        BlobHash.of(CardDocument.from(body).toByteArray(Charsets.UTF_8)).value

    /** Announces changed cards as a JSON object: card ID to {revision, source?}. */
    fun notifyChanges(ids: Iterable<String>) {
        val changed = ids.distinct()
        pendingChanges.get()?.let { pending -> pending.addAll(changed); return }
        if (changed.isEmpty()) return
        val payload = JSONObject()
        store.transaction {
            changed.forEach { id ->
                val revision = generated[id]?.let { generatedRevision(it.body) }
                    ?: runCatching { CardId(id) }.getOrNull()?.let { card(it)?.lifecycleRevision() }.orEmpty()
                val entry = JSONObject().put("revision", revision)
                val source = generated[id]?.let { row -> if (revision == generatedRevision(row.body)) row.source?.toJson() else null }
                    ?: sourceForInTransaction(id, revision)
                source?.let { entry.put("source", it) }
                payload.put(id, entry)
            }
        }
        runCatching { onChange(payload.toString()) }
    }

    fun create(name: String, content: String, purpose: String = "", id: CardId = CardId.new()): CardId {
        val source = activeSource.get() ?: CardChangeSource.self()
        val path = requireNotNull(cleanName(name)) { "卡名无效" }
        require(!isProgramCard(path))
        store.transaction {
            check(!hasCardId(id))
            putWithMedia(Card(id, path.substringAfterLast('/'),path.substringBeforeLast('/',""),content,normalize(purpose),updatedAt = System.currentTimeMillis()))
            rememberSource(listOf(id.value), source)
        }
        notifyChanges(listOf(id.value))
        return id
    }
    fun save(name: String, content: String, purpose: String? = null): Boolean {
        val source = activeSource.get() ?: CardChangeSource.self()
        if (isProgramCard(name) || cleanName(name) == null) return false
        val path = requireNotNull(cleanName(name))
        val id = store.transaction {
            val current = findCard(path)
            if (current == null && hasCardId(CardId(path))) return@transaction null
            val next = current ?: Card(CardId.new(),path.substringAfterLast('/'),path.substringBeforeLast('/',""))
            putWithMedia(next.copy(document=content,purpose=purpose?.let(::normalize) ?: next.purpose,updatedAt=System.currentTimeMillis()))
            rememberSource(listOf(next.id.value), source)
            next.id
        } ?: return false
        notifyChanges(listOf(id.value))
        return true
    }
    /** Writes [document] over the version read as [revision]; a change made since then is a version conflict. */
    fun writeRead(cardId: String, revision: String, document: String): String {
        val source = activeSource.get() ?: CardChangeSource.self()
        val status = store.transaction {
            val current = runCatching { CardId(cardId) }.getOrNull()?.let { card(it) } ?: return@transaction "not_found"
            if (isProgramCard(current.id.value) || isProgramCard(current.path))
                throw com.mindtravel.reduction.runtime.loading.tool.ToolProblem("permission", "程序卡只读")
            if (current.lifecycleRevision() != revision) return@transaction "version_conflict"
            WorkflowPromptCards.requireEditable(current.path, WorkflowPromptCards.Writer.AGENT)
            putWithMedia(current.copy(document = CardDocument.from(document),
                updatedAt = maxOf(System.currentTimeMillis(), Math.addExact(current.updatedAt, 1L))))
            rememberSource(listOf(cardId), source)
            "saved"
        }
        if (status == "saved") notifyChanges(listOf(cardId))
        return status
    }

    override fun quickEditTool(messageId: String, pointer: String?): com.mindtravel.reduction.runtime.loading.tool.ChatTool =
        QuickEdit(this, messageId, pointer?.let { runCatching { JSONObject(it) }.getOrNull() })

    override fun messageUndo(messageId: String): CardLinks.Undo? = QuickEdit.undo(this, messageId)

    private fun editorCardScope(library: LibraryId): String {
        val generation = CardWriteGeneration.read(cache.absoluteFile.parentFile)
        return BlobHash.of(JSONArray(listOf(generation, library.value)).toString().toByteArray(Charsets.UTF_8)).value
    }

    override fun cardWriteScope(): String = store.transaction { editorCardScope(libraryId) }

    fun cardEditorSnapshot(cardId: String): String = store.transaction {
        generated[cardId]?.let { program ->
            val revision = generatedRevision(program.body)
            return@transaction JSONObject().put("cardId", cardId).put("path", program.info.name)
                .put("revision", revision).put("scope", editorCardScope(libraryId))
                .put("content", CardDocument.from(program.body))
                .apply { if (revision == generatedRevision(program.body)) program.source?.let { put("source", it.toJson()) } }.toString()
        }
        val id = runCatching { CardId(cardId) }.getOrNull() ?: return@transaction ""
        val row = card(id) ?: return@transaction ""
        if (isProgramCard(id.value) || isProgramCard(row.path)) return@transaction ""
        val revision = row.lifecycleRevision()
        JSONObject().put("cardId", id.value).put("path", row.path).put("revision", revision)
            .put("scope", editorCardScope(libraryId)).put("content", CardDocument.from(row.document))
            .put("stamps", blockStamps(row))
            .apply { sourceForInTransaction(id.value, revision)?.let { put("source", it) } }.toString()
    }

    private fun undoKey(cardId: String) = "card-undo:" + cardId

    /** Record what an assistant reply changed, including a rename; changes in one reply fold into one undo. */
    fun recordAssistantUndo(before: Card, after: Card, reply: String? = null) {
        if (before.lifecycleRevision() == after.lifecycleRevision()) return
        val tag = reply?.takeIf(String::isNotBlank).orEmpty()
        store.transaction {
            val existing = meta(undoKey(after.id.value))?.let { runCatching { JSONObject(it) }.getOrNull() }
            val sameReply = existing != null && existing.optString("afterRevision") == before.lifecycleRevision() &&
                (if (reply.isNullOrBlank()) existing.optString("reply").isEmpty() else existing.optString("reply") == tag)
            val record = if (sameReply) JSONObject(existing.toString()).put("title", after.path)
                .put("afterRevision", after.lifecycleRevision()).put("undone", false)
                .put("beforePath", existing.optString("beforePath").ifEmpty { before.path })
            else JSONObject().put("title", after.path).put("beforeRevision", before.lifecycleRevision()).put("afterRevision", after.lifecycleRevision())
                .put("beforeContent", CardDocument.from(before.document)).put("beforePath", before.path)
                .put("undone", false).put("reply", tag)
            setMeta(undoKey(after.id.value), record.toString())
        }
    }

    fun assistantUndoRecord(cardId: String): JSONObject? = store.transaction {
        meta(undoKey(cardId))?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() }
    }

    private fun PersonalTransaction.isUndoAvailable(cardId: String, beforeRevision: String): Boolean {
        val record = meta(undoKey(cardId))?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() } ?: return false
        if (record.optBoolean("undone") || record.optString("beforeRevision") != beforeRevision) return false
        val current = runCatching { CardId(cardId) }.getOrNull()?.let { card(it) } ?: return false
        return current.lifecycleRevision() == record.optString("afterRevision")
    }

    override fun availableUndos(undos: List<CardLinks.Undo>): List<CardLinks.Undo> = runCatching {
        store.transaction {
            undos.filter { undo ->
                CardLinks.batchOf(undo)?.let { batch ->
                    return@filter cardBatch(runCatching { CardBatchId(batch) }.getOrNull() ?: return@filter false)
                        ?.entries?.any { !it.undone && batchUndoProblem(it, card(it.cardId)) == null } == true
                }
                val id = runCatching { java.net.URLDecoder.decode(undo.href.removePrefix("#card="), "UTF-8") }.getOrDefault("")
                id.isNotEmpty() && isUndoAvailable(id, undo.beforeRevision)
            }
        }
    }.getOrDefault(emptyList())

    /**
     * The one undo write path: the open-card button, reply entry and card tool all call this.
     * `{batchId}` or `{taskId}` undoes a whole batch instead; with `preview: true` it only describes it.
     */
    fun undoCard(requestJson: String): String {
        val source = activeSource.get() ?: CardChangeSource.self()
        val request = runCatching { JSONObject(requestJson) }.getOrNull() ?: return editorWriteResult("invalid").toString()
        if (request.has("batchId") || request.has("taskId")) {
            val task = request.optString("taskId")
            if (task.length > 256 || task.any(Char::isISOControl)) return editorWriteResult("invalid").toString()
            val batchId = request.optString("batchId").ifEmpty { if (task.isBlank()) "" else cardBatchId(taskBatchKey(task)) }
            if (!request.optBoolean("preview")) return undoCardBatch(batchId)
            return cardBatchJson(batchId).ifEmpty { editorWriteResult("not_found").toString() }
        }
        val cardId = request.optString("cardId")
        val operationId = request.optString("operationId").takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val content = if (!request.has("content") || request.isNull("content")) null
            else request.opt("content") as? String ?: return editorWriteResult("invalid").toString()
        val revision = if (content == null) request.optString("beforeRevision") else request.optString("revision")
        if (cardId.isBlank() || cardId.length > 256 || cardId.any(Char::isISOControl) ||
            !revision.matches(Regex("[0-9a-f]{64}")) || operationId.length > 256 || operationId.any(Char::isISOControl))
            return editorWriteResult("invalid").toString()
        val signature = JSONArray(listOf("card-undo-v1", cardId, revision, content ?: JSONObject.NULL))
        val (result, first) = try {
            store.transaction {
                val scope = request.optString("scope")
                if (scope.isNotEmpty() && scope != editorCardScope(libraryId))
                    return@transaction editorWriteResult("scope_changed") to false
                retryableCardWrite("undo:" + operationId, signature) {
                    applyUndoCard(cardId, revision, content)
                }.also { (receipt, _) ->
                    if (receipt.optString("status") == "saved") rememberSource(listOf(receipt.optString("cardId")), source)
                }
            }
        } catch (failure: CardLifecycleException) {
            if (failure.code != "operation_conflict") throw failure
            return editorWriteResult(failure.code).toString()
        }
        if (first && result.optString("status") == "saved")
            notifyChanges(listOf(result.getString("cardId")))
        return result.toString()
    }

    private fun PersonalTransaction.applyUndoCard(cardId: String, revision: String, content: String?): JSONObject {
        val id = runCatching { CardId(cardId) }.getOrNull() ?: return editorWriteResult("not_found")
        val current = card(id) ?: return editorWriteResult("not_found")
        if (isProgramCard(current.id.value) || isProgramCard(current.path)) return editorWriteResult("invalid")
        val record = meta(undoKey(cardId))?.let { runCatching { JSONObject(it) }.getOrNull() }
        val previous = if (content != null) {
            if (current.lifecycleRevision() != revision) return editorWriteResult("version_conflict")
            content
        } else {
            if (record == null || record.optBoolean("undone") || record.optString("beforeRevision") != revision)
                return editorWriteResult(if (record == null || record.optBoolean("undone")) "not_found" else "version_conflict")
            if (current.lifecycleRevision() != record.optString("afterRevision")) return editorWriteResult("version_conflict")
            record.getString("beforeContent")
        }
        WorkflowPromptCards.requireEditable(current.path, WorkflowPromptCards.Writer.USER)
        val beforePath = if (content == null) record?.optString("beforePath")?.takeIf { it.isNotBlank() } else null
        val restored = if (beforePath != null && beforePath != current.path) {
            val folder = beforePath.substringBeforeLast('/', "")
            val title = beforePath.substringAfterLast('/')
            if (cardDestinationOccupied(current.id, folder, title)) return editorWriteResult("path_conflict")
            WorkflowPromptCards.requireEditable(beforePath, WorkflowPromptCards.Writer.USER)
            current.copy(folder = folder, title = title)
        } else current
        val next = restored.copy(document = CardDocument.from(previous),
            updatedAt = maxOf(System.currentTimeMillis(), Math.addExact(current.updatedAt, 1L)))
        putWithMedia(next)
        if (record != null && (record.optString("beforeRevision") == revision || content != null && record.optString("afterRevision") == revision))
            setMeta(undoKey(cardId), JSONObject(record.toString()).put("undone", true).toString())
        return editorWriteResult("saved", card(id))
    }

    /** The batch that collects every card change made under [key], such as [taskBatchKey]. */
    fun cardBatchId(key: String): String = UUID.nameUUIDFromBytes(("card-batch:" + key).toByteArray(Charsets.UTF_8)).toString()

    /**
     * Adds one card change to the batch for [key]. A batch keeps the version it first saw; if someone else
     * changed the card in between, undo goes back only to that later version and never past it.
     */
    fun recordBatchChange(key: String, source: CardChangeSource, before: Card?, after: Card?) {
        store.transaction { recordBatchEntry(key, source, before, after) }
    }

    private fun PersonalTransaction.recordBatchEntry(key: String, source: CardChangeSource, before: Card?, after: Card?) {
        val card = after ?: before ?: return
        val afterRevision = after?.lifecycleRevision().orEmpty()
        val beforeRevision = before?.lifecycleRevision().orEmpty()
        if (beforeRevision == afterRevision || isProgramCard(card.id.value) || isProgramCard(card.path)) return
        val id = CardBatchId(cardBatchId(key))
        run {
            val existing = cardBatch(id)
            if (existing == null) cardBatches().sortedByDescending { it.at }.drop(MAX_BATCHES - 1).forEach { deleteCardBatch(it.id) }
            val entries = existing?.entries.orEmpty().toMutableList()
            val index = entries.indexOfFirst { it.cardId == card.id }
            val previous = entries.getOrNull(index)
            val entry = if (previous != null && !previous.undone && previous.afterRevision == beforeRevision)
                previous.copy(afterRevision = afterRevision) else CardBatchEntry(card.id, before, afterRevision)
            if (index >= 0) entries[index] = entry else entries += entry
            put(CardBatch(id, source.toJson().toString(), existing?.at ?: System.currentTimeMillis(), entries))
        }
    }

    /** Why one batch entry cannot be undone now, or null. A card changed after the batch is never overwritten. */
    private fun PersonalTransaction.batchUndoProblem(entry: CardBatchEntry, current: Card?): String? {
        if (entry.afterRevision.isEmpty()) { if (current != null) return "changed" }
        else if (current == null) return "deleted"
        else if (current.lifecycleRevision() != entry.afterRevision) return "changed"
        for (path in listOfNotNull(current?.path, entry.before?.path)) {
            if (isProgramCard(path) || runCatching { WorkflowPromptCards.requireEditable(path, WorkflowPromptCards.Writer.USER) }.isFailure)
                return "protected"
        }
        val before = entry.before ?: return null
        if (cardDestinationOccupied(before.id, before.folder, before.title)) return "path_conflict"
        if (before.attachments.any { !hasOriginal(it.content) }) return "attachment_missing"
        return null
    }

    private fun batchState(entry: CardBatchEntry, problem: String?) = when {
        entry.undone -> "undone"
        problem != null -> problem
        else -> "available"
    }

    /** The batch's cards and whether each can still be undone, or "" when there is no such batch. */
    fun cardBatchJson(batchId: String): String = store.transaction {
        val batch = runCatching { CardBatchId(batchId) }.getOrNull()?.let(::cardBatch) ?: return@transaction ""
        JSONObject().put("status", "found").put("id", batch.id.value).put("at", batch.at)
            .put("source", runCatching { JSONObject(batch.source) }.getOrDefault(JSONObject()))
            .put("cards", JSONArray(batch.entries.map { entry ->
                val current = card(entry.cardId)
                val problem = if (entry.undone) null else batchUndoProblem(entry, current)
                JSONObject().put("cardId", entry.cardId.value).put("path", (current ?: entry.before)?.path ?: JSONObject.NULL)
                    .put("created", entry.before == null).put("deleted", entry.afterRevision.isEmpty())
                    .put("state", batchState(entry, problem))
            })).toString()
    }

    /**
     * Puts every card of one batch back to its version before the batch: changed cards get their old
     * version, created cards go to the recycle bin and deleted cards return. Cards changed after the
     * batch are skipped and listed, as are cards whose earlier originals this device does not have.
     */
    fun undoCardBatch(batchId: String): String {
        val source = activeSource.get() ?: CardChangeSource.self()
        val id = runCatching { CardBatchId(batchId) }.getOrNull() ?: return JSONObject().put("status", "invalid").toString()
        val touched = mutableListOf<String>()
        val result = store.writeTransaction {
            val batch = cardBatch(id) ?: return@writeTransaction JSONObject().put("status", "not_found")
            val done = JSONArray()
            val skipped = JSONArray()
            val entries = batch.entries.map { entry ->
                if (entry.undone) return@map entry
                val current = card(entry.cardId)
                val problem = batchUndoProblem(entry, current)
                if (problem != null) {
                    skipped.put(JSONObject().put("cardId", entry.cardId.value)
                        .put("path", (current ?: entry.before)?.path ?: JSONObject.NULL).put("reason", problem))
                    return@map entry
                }
                val before = entry.before
                if (before == null) trashCard(entry.cardId, requireNotNull(current).lifecycleRevision(), UUID.randomUUID().toString())
                else put(before.copy(updatedAt = maxOf(System.currentTimeMillis(), Math.addExact(current?.updatedAt ?: before.updatedAt, 1L))))
                touched += entry.cardId.value
                done.put(JSONObject().put("cardId", entry.cardId.value).put("path", requireNotNull(before ?: current).path)
                    .put("status", if (before == null) "deleted" else "restored"))
                entry.copy(undone = true)
            }
            if (entries != batch.entries) put(batch.copy(entries = entries))
            rememberSource(touched, source)
            JSONObject().put("status", when {
                skipped.length() == 0 -> "undone"
                done.length() == 0 -> "skipped"
                else -> "partial"
            }).put("batchId", id.value).put("undone", done).put("skipped", skipped)
        }
        notifyChanges(touched)
        return result.toString()
    }

    override fun submitCardWrite(requestJson: String): String {
        val source = activeSource.get() ?: CardChangeSource.self()
        val request = try {
            EditorCardWrite.parse(requestJson)
        } catch (_: org.json.JSONException) {
            return editorWriteResult("invalid").toString()
        } catch (_: IllegalArgumentException) {
            return editorWriteResult("invalid").toString()
        }
        val (result, first) = try {
            store.transaction {
                if (request.scope != editorCardScope(libraryId))
                    return@transaction editorWriteResult("scope_changed") to false
                retryableCardWrite("editor:" + request.operationId, request.signature(),
                    readReceipt = { raw -> requireNotNull(CardWriteContract.parse(raw, request.action)) { "Invalid card-write receipt" } }) {
                    CardWriteContract.requireReceipt(applyEditorCardWrite(request), request.action)
                }.also { (receipt, _) ->
                    CardWriteContract.requireReceipt(receipt, request.action)
                    if (CardWriteContract.classify(receipt, request.action) == "success")
                        rememberSource(listOf(receipt.optString("cardId")), source)
                }
            }
        } catch (failure: CardLifecycleException) {
            if (failure.code != "operation_conflict") throw failure
            return editorWriteResult(failure.code).toString()
        }
        if (first && CardWriteContract.classify(result, request.action) == "success")
            notifyChanges(listOf(result.getString("cardId")))
        return result.toString()
    }

    private fun PersonalTransaction.applyEditorCardWrite(request: EditorCardWrite): JSONObject {
        val path = request.path?.let {
            cleanName(it)?.takeUnless(::isProgramCard) ?: return editorWriteResult("invalid")
        }
        val folder = path?.substringBeforeLast('/', "")
        val title = path?.substringAfterLast('/')
        if ((request.purpose?.length ?: 0) > MAX_PURPOSE) return editorWriteResult("limit")
        if (request.action == "create") {
            WorkflowPromptCards.requireEditable(requireNotNull(path), WorkflowPromptCards.Writer.USER)
            val id = CardId.new()
            if (request.rejectExistingPath && cardDestinationOccupied(id, requireNotNull(folder), requireNotNull(title)))
                return editorWriteResult("path_conflict")
            val row = Card(id, requireNotNull(title), requireNotNull(folder), CardDocument.from(requireNotNull(request.content)),
                normalize(request.purpose.orEmpty()), updatedAt = System.currentTimeMillis())
            putWithMedia(row)
            return editorWriteResult("created", requireNotNull(card(id)))
        }
        if (request.action == "restore") {
            val info = trashInfo(requireNotNull(request.trashId)) ?: return editorWriteResult("not_found")
            if (isProgramCard(info.cardId.value) || isProgramCard(info.path)) return editorWriteResult("invalid")
            WorkflowPromptCards.requireEditable(path ?: info.path, WorkflowPromptCards.Writer.USER)
            return applyEditorLifecycle(request.action, request.operationId, null, null, request.trashId, folder, title)
        }
        val current = card(requireNotNull(request.cardId)) ?: return editorWriteResult("not_found")
        if (isProgramCard(current.id.value) || isProgramCard(current.path)) return editorWriteResult("invalid")
        if (request.revision != current.lifecycleRevision()) return editorWriteResult("version_conflict")
        WorkflowPromptCards.requireEditable(path ?: current.path, WorkflowPromptCards.Writer.USER)
        if (request.action != "save") {
            return applyEditorLifecycle(request.action, request.operationId, current.id, request.revision, null, folder, title)
        }
        val next = current.copy(document = CardDocument.from(requireNotNull(request.content)),
            purpose = request.purpose?.let(::normalize) ?: current.purpose,
            updatedAt = maxOf(System.currentTimeMillis(), Math.addExact(current.updatedAt, 1L)))
        putWithMedia(next)
        return editorWriteResult("saved", requireNotNull(card(current.id)))
    }

    private fun editorWriteResult(status: String, row: Card? = null): JSONObject = JSONObject().put("status", status).apply {
        row?.let {
            put("cardId", it.id.value)
            put("path", it.path)
            put("revision", it.lifecycleRevision())
            put("attachmentIds", JSONArray(it.attachments.map { ref -> ref.id.value }))
        }
    }.also { CardWriteContract.requireReceipt(it) }

    fun lifecycleRevision(reference: String): String = store.transaction {
        (findCard(reference) ?: throw CardLifecycleException("not_found","卡片不存在")).lifecycleRevision()
    }

    /** The one card rename entry for the editor, its bridge and the model card tool. */
    @JvmOverloads fun rename(from: String, to: String, expectedRevision: String? = null,
                             writer: WorkflowPromptCards.Writer = WorkflowPromptCards.Writer.USER,
                             operationId: String? = null): RenameResult {
        val source = activeSource.get() ?: if (writer == WorkflowPromptCards.Writer.AGENT)
            CardChangeSource.assistant() else CardChangeSource.self()
        val path = cleanName(to)
            ?: return RenameResult("forbidden", from = from, reason = "卡名无效")
        if (isProgramCard(from))
            return RenameResult("forbidden", from = from, to = path, reason = "内置卡片不能改名")
        var found: Card? = null
        val result = store.transaction {
            val row = findCard(from)
            if (row == null) {
                val old = renamedPathOf(from)
                return@transaction RenameResult("not_found", reason = "卡片不存在", renamedTo = old)
            }
            found = row
            if (isProgramCard(row.id.value) || isProgramCard(row.path) || isProgramCard(path))
                return@transaction RenameResult("forbidden", cardId = row.id.value, from = row.path, to = path,
                    reason = "内置卡片不能改名")
            try {
                WorkflowPromptCards.requireEditable(row.path, writer)
                WorkflowPromptCards.requireEditable(path, writer)
            } catch (error: IllegalArgumentException) {
                return@transaction RenameResult("forbidden", cardId = row.id.value, from = row.path, to = path,
                    reason = error.message ?: "这张卡片不能改名")
            }
            val expected = expectedRevision ?: row.lifecycleRevision()
            if (row.lifecycleRevision() != expected)
                return@transaction RenameResult("version_conflict", cardId = row.id.value,
                    from = row.path, to = path, reason = "卡片版本已变化，请重新读取")
            val folder = path.substringBeforeLast('/', "")
            val title = path.substringAfterLast('/')
            if (path != row.path && cardDestinationOccupied(row.id, folder, title)) {
                val existing = findCard(path)
                return@transaction RenameResult("path_conflict", cardId = row.id.value, from = row.path, to = path,
                    reason = "目标位置已有另一张卡片", existingCardId = existing?.id?.value,
                    existingPath = existing?.path ?: path)
            }
            val opId = operationId ?: UUID.randomUUID().toString()
            val previous = lifecycleReceipt(opId)
            if (previous != null && (previous.action != "move" || previous.cardId != row.id ||
                    previous.toPath != path || previous.beforeRevision != expected))
                return@transaction RenameResult("version_conflict", cardId = row.id.value, from = row.path, to = path,
                    reason = "操作编号已用于不同请求")
            val receipt = moveCard(row.id, folder, title, expected, opId)
            rememberSource(listOf(receipt.cardId.value), source)
            RenameResult("renamed", cardId = receipt.cardId.value, from = receipt.fromPath, to = receipt.toPath,
                revision = receipt.afterRevision)
        }
        if (result.status == "renamed" && result.cardId != null) notifyChanges(listOf(result.cardId))
        return result
    }

    /** Bridge request used by the editor: one independent rename request with its own operation identity. */
    fun renameCard(requestJson: String): String {
        val request = runCatching { JSONObject(requestJson) }.getOrNull()
            ?: return JSONObject().put("status", "invalid").toString()
        val scope = request.optString("scope")
        if (scope.isNotEmpty() && scope != cardWriteScope()) return JSONObject().put("status", "scope_changed").toString()
        val cardId = request.optString("cardId")
        val path = request.optString("path")
        val revision = request.optString("revision")
        val operationId = request.optString("operationId").takeIf { it.isNotBlank() }
        if (cardId.isBlank() || path.isBlank() || !revision.matches(Regex("[0-9a-f]{64}")) ||
            operationId != null && (operationId.length > 256 || operationId.any(Char::isISOControl)))
            return JSONObject().put("status", "invalid").toString()
        return rename(cardId, path, revision, WorkflowPromptCards.Writer.USER, operationId).toJson().toString()
    }

    @JvmOverloads fun delete(name: String, expectedRevision: String? = null): Boolean {
        if (isProgramCard(name)) return false
        WorkflowPromptCards.requireEditable(name, WorkflowPromptCards.Writer.USER)
        val receipt = store.transaction {
            val row = findCard(name) ?: return@transaction null
            trashCard(row.id,expectedRevision ?: row.lifecycleRevision(),UUID.randomUUID().toString())
        } ?: return false
        notifyChanges(listOf(receipt.cardId.value))
        return true
    }

    /**
     * Moves every card under [folder] to the trash in one write transaction and one receipt.
     * A repeated [operationId] returns the original receipt instead of deleting again.
     */
    @JvmOverloads fun deleteFolder(folder: String, operationId: String, writePrefix: String? = null,
                                   editing: String? = null): JSONObject {
        val path = cleanName(folder) ?: return folderDeleteResult("invalid")
        val prefix = writePrefix?.trim()?.trimEnd('/')?.takeIf(String::isNotEmpty)
        val editingPath = editing?.let(::cleanName)
        val request = JSONArray(listOf("delete-folder", path, prefix ?: JSONObject.NULL, editingPath ?: JSONObject.NULL))
        val result = store.writeTransaction {
            trashFolder(path, operationId, request) {
                when {
                    prefix != null && !CardNames.isWithin(path, prefix) ->
                        folderDeleteResult("outside_scope").put("folder", path)
                    editingPath != null && CardNames.isWithin(editingPath, path) ->
                        folderDeleteResult("editing").put("folder", path).put("path", editingPath)
                    else -> list().firstOrNull { isProgramCard(it.id) && CardNames.isWithin(it.name, path) }
                        ?.let { folderDeleteResult("locked").put("folder", path).put("name", it.name) }
                }
            }
        }
        if (result.optString("status") == "deleted-folder") {
            val ids = result.getJSONArray("cardIds")
            notifyChanges((0 until ids.length()).map { ids.getString(it) })
        }
        return result
    }

    private fun folderDeleteResult(status: String) = JSONObject().put("status", status)

    /** The bridge entry: parse the folder request, check the current library, then delete the folder. */
    fun deleteFolderRequest(raw: String): String {
        val request = runCatching { JSONObject(raw) }.getOrNull()
            ?: return folderDeleteResult("invalid").toString()
        val folder = request.optString("folder").takeIf(String::isNotEmpty)
            ?: return folderDeleteResult("invalid").toString()
        val operationId = request.optString("operationId")
        val uuid = runCatching { UUID.fromString(operationId) }.getOrNull()
        if (uuid == null || uuid.toString() != operationId) return folderDeleteResult("invalid").toString()
        val scope = request.optString("scope").takeIf(String::isNotEmpty)
        if (scope != null && scope != cardWriteScope()) return folderDeleteResult("scope_changed").toString()
        val writePrefix = request.optString("writePrefix").takeIf(String::isNotEmpty)
        val editing = request.optString("editing").takeIf(String::isNotEmpty)
        return deleteFolder(folder, operationId, writePrefix, editing).toString()
    }

    fun trashListJson(): String = JSONArray(store.transaction { trashIndex() }.map {
        JSONObject().put("trashId",it.trashId).put("id",it.cardId.value).put("path",it.path).put("deletedAt",it.deletedAt)
    }).toString()

    fun restoreFromTrash(trashId: String): Boolean {
        val source = activeSource.get() ?: CardChangeSource.self()
        val receipt = store.transaction {
            val entry = trashedCard(trashId) ?: return@transaction null
            if (isProgramCard(entry.card.path)) return@transaction null
            WorkflowPromptCards.requireEditable(entry.card.path, WorkflowPromptCards.Writer.USER)
            restoreCard(trashId,UUID.randomUUID().toString()).also { rememberSource(listOf(it.cardId.value), source) }
        } ?: return false
        notifyChanges(listOf(receipt.cardId.value))
        return true
    }

    fun addSuggestion(name: String, args: JSONObject): String = suggestions.add(name,args).also { notifyChanges(listOf(idOf(name).value)) }
    fun resolveSuggestion(name: String, id: String): Boolean = suggestions.resolve(name,id).also { if(it) notifyChanges(listOf(idOf(name).value)) }
    override fun listAttachments(card: String): List<AttachmentRef> = resolve(card)?.attachments.orEmpty()
    override fun openOriginal(id: AttachmentId): InputStream = store.openOriginal(id)
    override val deliverableKinds: List<String>
        get() = CardDeliveryEvidence.entries.map { it.declared }
    override fun deliverableProblem(kinds: List<String>): String? {
        val seen = mutableSetOf<String>()
        for (kind in kinds) {
            CardDeliveryEvidence.of(kind) ?: return "deliverables 只能填 " + deliverableKinds.joinToString("、")
            if (!seen.add(kind)) return "deliverables 不能重复：$kind"
        }
        return null
    }
    override fun missingCardDelivery(declared: List<String>, ids: List<String>): String? =
        missingDeclaredCardDelivery(declared, ids, { id -> store.card(CardId(id)) }, ::openOriginal)
    override fun deliverableGuide(kinds: List<String>): String? =
        kinds.mapNotNull { CardDeliveryEvidence.of(it)?.guide?.takeIf(String::isNotBlank) }
            .joinToString("\n").takeIf(String::isNotBlank)
    fun attachment(id: String) = store.attachment(AttachmentId(id))
    fun attach(reference: String, filename: String, mediaType: String, input: InputStream): AttachmentRef {
        require(!isProgramCard(reference))
        val source = activeSource.get() ?: CardChangeSource.self()
        val id = idOf(reference)
        val ref = store.transaction {
            attach(id,filename,mediaType,input).also { rememberSource(listOf(id.value), source) }
        }
        notifyChanges(listOf(id.value))
        return ref
    }

    /**
     * Removes one attachment reference and every authored reference to it. The original
     * bytes remain content-addressed; no shared bytes are rewritten here.
     */
    fun deleteAttachment(reference: String, attachment: String, revision: String, operationId: String): JSONObject {
        require(!isProgramCard(reference))
        val source = activeSource.get() ?: CardChangeSource.self()
        val cardId = idOf(reference)
        val result = store.writeTransaction {
            retryableCardWrite("attachment-delete:${cardId.value}:$operationId",
                JSONArray().put(cardId.value).put(attachment).put(revision)) {
                val row = findCard(reference) ?: throw CardLifecycleException("not_found", "卡片不存在")
                if (row.lifecycleRevision() != revision)
                    throw CardLifecycleException("version_conflict", "卡片在你读过之后被改了，重新读取后再改；不要用旧内容覆盖。")
                val ref = row.attachments.singleOrNull { it.id.value == attachment }
                    ?: throw CardLifecycleException("not_found", "附件 ID 不在此卡片")
                val next = row.copy(
                    document = removeAttachmentReferences(row.document, ref.id.value),
                    attachments = row.attachments.filterNot { it.id == ref.id },
                    updatedAt = maxOf(System.currentTimeMillis(), row.updatedAt + 1)
                )
                put(next)
                JSONObject().put("status", "deleted").put("id", ref.id.value).put("name", ref.filename)
                    .put("cardId", cardId.value).put("revision", next.lifecycleRevision())
            }.first.also { if (it.optString("status") == "deleted") rememberSource(listOf(cardId.value), source) }
        }
        notifyChanges(listOf(cardId.value))
        return result
    }

    private fun removeAttachmentReferences(document: String, id: String): String {
        if (!document.contains("a_$id")) return document
        val doc = org.jsoup.Jsoup.parse(document).apply { outputSettings().prettyPrint(false) }
        fun owns(element: org.jsoup.nodes.Element): Boolean =
            CardAssetIds.storeId(element.attr("data-asset")) == id
        fun refersToAnother(element: org.jsoup.nodes.Element): Boolean =
            CardAssetIds.storeId(element.attr("data-asset"))?.let { it != id } == true
        fun hasAuthoredText(block: org.jsoup.nodes.Element): Boolean =
            block.select("blockquote[data-pdf-note], [data-pdf-note], p:not([data-pdf-version]), li, td")
                .any { it.text().isNotBlank() }
        val targets = doc.select("[data-asset]").filter(::owns)
        if (targets.isEmpty()) return document
        for (target in targets) {
            val parent = target.parent()
            val block = target.closest("figure, section[data-card-attachment-block], section[data-pdf-group]")
            val keepsOthers = block?.select("[data-asset]")
                ?.any { it !== target && refersToAnother(it) } == true
            if (block != null && !keepsOthers && !hasAuthoredText(block)) {
                block.remove()
            } else {
                target.remove()
                if (parent != null && parent.tagName() in setOf("p", "figcaption", "li") &&
                    parent.text().isBlank() && parent.select("img,audio,video,svg,table,pre").isEmpty()) parent.remove()
            }
        }
        doc.select("figure:empty, section[data-card-attachment-block]:empty, section[data-pdf-group]:empty, p:empty, figcaption:empty").remove()
        if (doc.select("[data-asset]").any(::owns))
            throw CardLifecycleException("invalid", "正文仍引用此附件，未删除")
        return doc.outerHtml()
    }
    // Imports can precede an editor's save. Draft bytes stay local until the card transaction takes ownership.
    private val draftMedia = File(cache,"draft-media")

    /** Stage an original without changing the open card's revision. Its first successful save owns it. */
    fun stageAttachment(filename: String, mediaType: String, bytes: ByteArray): String {
        require(bytes.size <= MAX_MEDIA_BYTES) { "附件超过 20 MB" }
        val ref = AttachmentRef(AttachmentId.new(), filename, mediaType.ifBlank { attachmentType(filename) }, BlobHash.of(bytes))
        val original = editorOriginal(ref)
        original.parentFile.mkdirs()
        try {
            original.writeBytes(bytes)
            store.transaction {
                setMeta("card-draft-attachment:" + ref.id.value, JSONArray(listOf(ref.filename, ref.mediaType, ref.content.value)).toString())
            }
        } catch (failure: Exception) {
            original.delete()
            throw failure
        }
        return ref.id.value
    }

    /** Release an abandoned insertion. Once the card has claimed it, only the card owns the original. */
    @Synchronized fun releaseStagedAttachment(key: String): Boolean {
        if (!FILE_ID.matches(key)) return false
        return store.writeTransaction {
            val pending = draftAttachment(AttachmentId(key)) ?: return@writeTransaction true
            try {
                if (pageDir.exists()) Files.newDirectoryStream(pageDir.toPath(), "$key.p*.jpg").use { pages ->
                    for (page in pages) if (PAGE_NAME.matches(page.fileName.toString())) Files.deleteIfExists(page)
                }
                Files.deleteIfExists(editorOriginal(pending).toPath())
            } catch (_: java.io.IOException) {
                return@writeTransaction false
            } catch (_: java.nio.file.DirectoryIteratorException) {
                return@writeTransaction false
            }
            setMeta("card-draft-attachment:" + key, null)
            true
        }
    }

    private fun PersonalTransaction.draftAttachment(id: AttachmentId): AttachmentRef? {
        val value = meta("card-draft-attachment:" + id.value) ?: return null
        val fields = JSONArray(value)
        return AttachmentRef(id, fields.getString(0), fields.getString(1), BlobHash(fields.getString(2)))
    }

    fun stagedAttachment(id: String): AttachmentRef? = if (!FILE_ID.matches(id)) null else
        store.transaction { draftAttachment(AttachmentId(id)) }

    fun previewAttachment(id: String): AttachmentRef? = if (!FILE_ID.matches(id)) null else
        store.transaction { attachment(AttachmentId(id)) ?: draftAttachment(AttachmentId(id)) }

    fun embeddedFileIds(body: String): List<String> = mediaReferences(body, ATTACHED_REF)

    private fun mediaReferences(body: String, pattern: Regex): List<String> {
        if ("data-asset" !in body && "media:" !in body && '&' !in body) return emptyList()
        val urls = authoredAttachmentAddresses(body)
        return urls.mapNotNull { pattern.matchEntire(it)?.groupValues?.get(1) }.distinct()
    }

    /** Rewrite only authored anchors, never literal text or code examples. */
    private fun PersonalTransaction.normalizeCardLinks(document: String): String {
        if (!document.contains("#card=")) return document
        val parsed = org.jsoup.Jsoup.parse(document).apply { outputSettings().prettyPrint(false) }
        var changed = false
        for (link in parsed.select("a[href^=#card=]")) {
            val raw = link.attr("href").removePrefix("#card=")
            val reference = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrNull() ?: continue
            val target = findCard(reference) ?: continue
            val next = "#card=" + java.net.URLEncoder.encode(target.id.value, "UTF-8")
            if (link.attr("href") != next) {
                link.attr("href", next)
                changed = true
            }
        }
        return if (changed) parsed.outerHtml() else document
    }

    private fun PersonalTransaction.putWithMedia(row: Card) {
        val references = mediaIn(row.document)
        val attachments = row.attachments.toMutableList()
        for (key in references) {
            if (attachments.any { it.id.value == key }) continue
            val shared = attachment(AttachmentId(key))
            val file = File(draftMedia,key)
            val hash = if (file.isFile) file.inputStream().use { putBlob(it) } else requireNotNull(shared) { "卡片引用缺少原件：$key" }.content
            attachments += AttachmentRef(AttachmentId(key),key,attachmentType(key),hash)
        }
        for (key in embeddedFileIds(row.document)) {
            val id = AttachmentId(key)
            if (attachments.any { it.id == id }) continue
            val existing = attachment(id)
            if (existing != null) {
                attachments += existing
                continue
            }
            val ref = requireNotNull(draftAttachment(id)) { "卡片引用缺少原件：$key" }
            check(originalCopy(ref).inputStream().use(::putBlob) == ref.content) { "附件校验失败：" + ref.filename }
            attachments += ref
            setMeta("card-draft-attachment:" + key, null)
        }
        val document = normalizeCardLinks(row.document)
        val before = card(row.id)
        val next = row.copy(document=document, attachments=attachments)
        put(next)
        stampWrite(before, card(row.id) ?: next)
    }
    override fun mediaIn(body: String): List<String> = mediaReferences(body, MEDIA_REF)
    override fun saveMedia(bytes: ByteArray, extension: String): String? {
        val kind = extension.lowercase().trim('.')
        if (kind !in MEDIA_KINDS || bytes.isEmpty() || bytes.size > MAX_MEDIA_BYTES) return null
        val id = "m" + UUID.randomUUID().toString().replace("-","").take(12) + "." + kind
        return if(putMedia(id,bytes)) id else null
    }
    fun putMedia(id: String, bytes: ByteArray): Boolean {
        if (!MEDIA_ID.matches(id) || bytes.isEmpty() || bytes.size > MAX_MEDIA_BYTES) return false
        draftMedia.mkdirs()
        val target = File(draftMedia,id)
        if (target.exists()) return false
        val tmp = File.createTempFile(".import-",".part",draftMedia)
        return try { tmp.writeBytes(bytes); Files.move(tmp.toPath(),target.toPath()); true } finally { tmp.delete() }
    }
    private fun extensionOf(ref: AttachmentRef): String? =
        ref.filename.substringAfterLast('.',"").lowercase().takeIf { it.matches(Regex("[a-z0-9]{1,12}")) }

    // Per-ID preview files let cancellation remove one abandoned original without invalidating an identical upload.
    private fun editorOriginal(ref: AttachmentRef): File {
        val suffix = extensionOf(ref)?.let { ".$it" }.orEmpty()
        return File(cache, "editor-originals/" + ref.id.value + "-" + ref.content.value + suffix)
    }

    fun originalCopy(ref: AttachmentRef): File {
        if (FILE_ID.matches(ref.id.value)) editorOriginal(ref).takeIf(File::isFile)?.let { return it }
        val dir = File(cache,"originals/" + ref.content.value)
        dir.mkdirs()
        val extension = extensionOf(ref)
        val file = File(dir,extension?.let { "original.$it" } ?: "original")
        if (!file.isFile) {
            val tmp = File.createTempFile(".render-",".tmp",dir)
            try {
                openOriginal(ref.id).use { input -> tmp.outputStream().use(input::copyTo) }
                tmp.setReadOnly()
                try { Files.move(tmp.toPath(),file.toPath()) } catch (_: java.nio.file.FileAlreadyExistsException) { }
            } finally { tmp.delete() }
        }
        return file
    }
    override fun mediaFile(id: String): File? {
        if (!MEDIA_ID.matches(id)) return null
        val ref = store.attachment(AttachmentId(id))
        return ref?.let(::originalCopy) ?: File(draftMedia,id).takeIf { it.isFile }
    }
    private val pageDir = File(cache,"pdf-pages")
    @Synchronized fun savePage(pdfId: String,page: Int,jpeg: ByteArray): Boolean {
        if (page !in 1..MAX_PDF_PAGES || jpeg.isEmpty() || jpeg.size > MAX_PAGE_BYTES) return false
        val ref = previewAttachment(pdfId)
        val isPdf = if (ref == null) pdfId.endsWith(".pdf") && mediaFile(pdfId) != null
            else ref.mediaType == "application/pdf" || ref.filename.endsWith(".pdf", ignoreCase = true)
        if (!isPdf) return false
        pageDir.mkdirs()
        File(pageDir,"$pdfId.p$page.jpg").writeBytes(jpeg)
        return true
    }
    fun pageFile(name: String): File? = name.takeIf { PAGE_NAME.matches(it) }?.let { File(pageDir,it).takeIf(File::isFile) }
    fun pages(pdfId: String): List<File> = if(!MEDIA_ID.matches(pdfId) && !FILE_ID.matches(pdfId)) emptyList() else
        (1..MAX_PDF_PAGES).map { File(pageDir,"$pdfId.p$it.jpg") }.takeWhile(File::isFile)
    override fun heldFile(name: String): File? {
        val attachment = name.removePrefix("file/")
        if (FILE_ID.matches(attachment)) return previewAttachment(attachment)?.let(::originalCopy)
        return mediaFile(name) ?: pageFile(name)
    }
    override fun heldMediaType(name: String): String? = previewAttachment(name.removePrefix("file/"))?.mediaType
    companion object {
        const val TASK_LEDGER_ID = "/task-ledger"
        /** Writers that are not the user; their blocks are not protected from one another. */
        private val AGENT_KINDS = setOf(CardChangeSource.ASSISTANT, CardChangeSource.ORGANIZER)
        /** One conversation message's card changes form one batch. */
        fun messageBatchKey(messageId: String) = "message:$messageId"
        /** Older batches are dropped when a new one starts. */
        const val MAX_BATCHES = 100
        /** One task's card changes form one batch. */
        fun taskBatchKey(taskId: String) = "task:$taskId"
        const val MAX_NAME = com.mindtravel.reduction.runtime.api.card.CardNames.MAX_LENGTH
        const val MAX_MEDIA_BYTES = 20 * 1024 * 1024
        val MEDIA_KINDS = setOf("jpg", "jpeg", "png", "webp", "gif", "svg", "m4a", "mp3", "wav", "ogg", "aac", "webm", "flac", "pdf", "json", "mp4", "mov")
        /** What is shown as a picture. */
        val PICTURE_KINDS = setOf("jpg", "jpeg", "png", "webp", "gif", "svg")

        /** Pictures a model can be handed as they are. A drawing is not one: it is lines to be drawn, not a picture of them. */
        val RASTER_KINDS = setOf("jpg", "jpeg", "png", "webp", "gif")

        const val MAX_PDF_PAGES = 200
        private const val MAX_PAGE_BYTES = 4 * 1024 * 1024
        private val PAGE_NAME = Regex("^(?:m[0-9a-f]{12}\\.pdf|[0-9a-f]{32})\\.p(\\d{1,3})\\.jpg$")
        private val FILE_ID = Regex("[0-9a-f]{32}")
        private val MEDIA_ID = Regex("^m[0-9a-f]{12}\\.[a-z0-9]{2,5}$")
        private val ATTACHED_REF = Regex("media:([0-9a-f]{32})(?![0-9a-f])")
        private val MEDIA_REF = Regex("media:(m[0-9a-f]{12}\\.[a-z0-9]{2,5})")
        const val MAX_PURPOSE = 120

        /** A usable card name, or null: one line, not blank, not too long. */
        fun cleanName(raw: String): String? = com.mindtravel.reduction.runtime.api.card.CardNames.cleanName(raw)
    }
}
