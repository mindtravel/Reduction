package com.mindtravel.reduction.data.storage.library

import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.data.sync.TransferParts
import com.mindtravel.reduction.runtime.api.materials.CardPublishTransaction
import com.mindtravel.reduction.runtime.api.materials.CardLifecycleReceipt
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.runtime.api.card.CardNames
import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.io.InputStream
import java.util.Base64

class PersonalTransaction internal constructor(private val sql: LedgerSql,
    modelCipher: () -> PersonalModelSettingsCipher? = { null }) : CardPublishTransaction {
    val modelSettings = PersonalModelSettings(this, modelCipher)
    private var active = true
    private val db: LedgerSql get() { check(active) { "Personal transaction has ended" }; return sql }
    internal var changed = false
    internal var rollbackOnly = false
    internal fun finish() { active = false }

    // Even if a batch caller catches a failed write, the outer transaction must roll back all its changes.
    private inline fun <T> mutation(work: () -> T): T = try {
        work()
    } catch (failure: Throwable) {
        rollbackOnly = true
        throw failure
    }

    val libraryId: LibraryId get() = LibraryId(db.rows("SELECT id FROM personal_library WHERE singleton=1").single().single())

    /** Pairing must verify the peer before adopting its library. The change commits alongside the first exchange. */
    fun adoptLibraryId(expected: LibraryId, adopted: LibraryId) {
        require(expected == libraryId) { "Personal library changed during pairing" }
        if (expected != adopted) {
            db.execute("UPDATE personal_library SET id=? WHERE singleton=1", adopted.value)
            changed = true
        }
    }

    private fun text(kind: String, id: String): String? {
        var found = false
        val value = buildString {
            db.scan("SELECT body FROM content_parts WHERE kind=? AND id=? ORDER BY part", kind, id) { row ->
                found = true
                append(row.single())
            }
        }
        return if (found) value else null
    }

    private fun setText(kind: String, id: String, value: String?) {
        db.execute("DELETE FROM content_parts WHERE kind=? AND id=?", kind, id)
        if (value == null) return
        // Android reads each part through a CursorWindow. Keep wide text and surrogate pairs intact.
        var start = 0
        var part = 0
        do {
            var end = minOf(start + 32768, value.length)
            if (end < value.length && value[end - 1].isHighSurrogate()) end--
            db.execute("INSERT INTO content_parts(kind,id,part,body) VALUES(?,?,?,?)",
                kind, id, (part++).toString(), value.substring(start, end))
            start = end
        } while (start < value.length)
    }

    /** Device-local numbering, pairing, the last agreed baseline and cutover receipts stay on this device. */
    override fun meta(key: String): String? = text("device", key)
    override fun setMeta(key: String, value: String?) = mutation { setText("device", key, value) }

    private fun <K,T> records(kind: String, key: (String) -> K, decode: (K, JSONArray) -> T): Map<K, Record<T>> =
        db.rows("SELECT id,deleted FROM records WHERE kind=? ORDER BY id", kind).associate { (raw, deleted) ->
            val id = key(raw)
            id to if (deleted == "1") Record.Deleted else Record.Present(decode(id, JSONArray(checkNotNull(text(kind, raw)))))
        }

    private fun write(kind: String, id: String, row: JSONArray) = mutation {
        db.execute("INSERT OR REPLACE INTO records(kind,id,deleted) VALUES(?,?,0)", kind, id)
        setText(kind, id, row.toString())
        changed = true
    }

    private fun remove(kind: String, id: String) = mutation {
        if (db.rows("SELECT deleted FROM records WHERE kind=? AND id=?", kind, id).singleOrNull()?.single() == "1") return@mutation
        db.execute("INSERT OR REPLACE INTO records(kind,id,deleted) VALUES(?,?,1)", kind, id)
        setText(kind, id, null)
        db.execute("DELETE FROM attachments WHERE owner_kind=? AND owner_id=?", kind, id)
        changed = true
    }

    private fun ref(row: List<String>) = AttachmentRef(AttachmentId(row[0]), row[1], row[2], BlobHash(row[3]))
    private fun refs(kind: String, id: String) = db.rows(
        "SELECT id,filename,mime,hash FROM attachments WHERE owner_kind=? AND owner_id=? ORDER BY position", kind, id
    ).map(::ref)

    fun attachment(id: AttachmentId) = db.rows("SELECT id,filename,mime,hash FROM attachments WHERE id=? ORDER BY owner_kind,owner_id LIMIT 1", id.value)
        .singleOrNull()?.let(::ref)
    fun listAttachments(id: CardId) = refs("card", id.value)

    private fun setRefs(kind: String, id: String, refs: List<AttachmentRef>) {
        db.execute("DELETE FROM attachments WHERE owner_kind=? AND owner_id=?", kind, id)
        refs.forEachIndexed { index, item ->
            require(db.rows("SELECT 1 FROM originals WHERE hash=?", item.content.value).isNotEmpty()) {
                "Missing original ${item.content.value}"
            }
            require(db.rows("SELECT 1 FROM attachments WHERE id=? AND hash<>? LIMIT 1", item.id.value, item.content.value).isEmpty()) {
                "An attachment ID must retain its original"
            }
            db.execute("INSERT INTO attachments(owner_kind,owner_id,id,filename,mime,hash,position) VALUES(?,?,?,?,?,?,?)",
                kind, id, item.id.value, item.filename, item.mediaType, item.content.value, index.toString())
        }
    }

    internal val transferParts get() = TransferParts(db)
    internal fun copyOriginal(hash: BlobHash, output: java.io.OutputStream) = db.copyOriginal(hash,output)

    override fun putBlob(input: InputStream): BlobHash = mutation { db.storeOriginal(input) }
    internal fun originalPart(hash: BlobHash, part: Int): ByteArray? = db.rows(
        "SELECT encoded FROM original_parts WHERE hash=? AND part=?", hash.value, part.toString()
    ).singleOrNull()?.single()?.let(Base64.getDecoder()::decode)

    private fun blob(hash: BlobHash): Blob {
        require(db.rows("SELECT 1 FROM originals WHERE hash=?", hash.value).isNotEmpty()) { "Missing original" }
        return OriginalInputStream(hash) { originalPart(hash, it) }.use { Blob(it.readBytes()) }
    }

    fun attach(cardId: CardId, filename: String, mediaType: String, input: InputStream): AttachmentRef = mutation {
        val card = requireNotNull(card(cardId)) { "Unknown card ID" }
        val ref = AttachmentRef(AttachmentId.new(), filename, mediaType, putBlob(input))
        put(card.copy(attachments = card.attachments + ref))
        ref
    }

    private fun readCard(id: CardId, row: JSONArray): Card {
        val name = db.rows("SELECT title,folder,updated FROM card_names WHERE id=?", id.value).single()
        return PersonalRows.card(id, name, row, listAttachments(id))
    }
    private fun readMessage(id: MessageId, row: JSONArray) = PersonalRows.message(id, row, refs("message", id.value))
    private fun cardRecords() = records("card", ::CardId, ::readCard)
    private fun memoRecords() = records("memo", ::MemoId, PersonalRows::memo)
    private fun messageRecords() = records("message", ::MessageId, ::readMessage)
    private fun suggestionRecords() = records("suggestion", ::SuggestionId, PersonalRows::suggestion)
    private fun batchRecords() = records("batch", ::CardBatchId, PersonalRows::batch)
    private fun <T> present(rows: Map<*,Record<T>>) = rows.values.mapNotNull { (it as? Record.Present)?.value }

    fun cards() = present(cardRecords())
    internal fun cardDirectory(hasSqlJson: Boolean): List<CardDirectoryEntry> {
        val entries = db.readCardDirectory(hasSqlJson)
        // The full reader validates every live attachment reference, even when listing only names.
        if (entries.isNotEmpty()) db.scan("""
            SELECT a.id,a.filename,a.mime,a.hash FROM attachments a
            JOIN records r ON r.kind=a.owner_kind AND r.id=a.owner_id
            WHERE a.owner_kind='card' AND r.deleted=0
        """.trimIndent()) { ref(it) }
        return entries
    }

    /** Every live card's stored document, one cursor over its pages; names and attachments are not read. */
    fun cardDocuments(visit: (CardId, String) -> Unit) {
        var current: String? = null
        val pages = StringBuilder()
        fun finish() { current?.let { visit(CardId(it), JSONArray(pages.toString()).getString(0)) }; pages.setLength(0) }
        db.scan("""
            SELECT p.id,p.body FROM content_parts p JOIN records r ON r.kind=p.kind AND r.id=p.id
            WHERE p.kind='card' AND r.deleted=0 ORDER BY p.id,p.part
        """.trimIndent()) { (id, body) ->
            if (id != current) { finish(); current = id }
            pages.append(body)
        }
        finish()
    }

    fun findByTitle(title: String): List<Card> =
        db.rows("SELECT id FROM card_names WHERE title=? ORDER BY folder,id", title).map { checkNotNull(card(CardId(it.single()))) }
    override fun card(id: CardId): Card? = text("card", id.value)?.let { readCard(id, JSONArray(it)) }
    /** A deleted card still owns its ID. A title matching that ID cannot take its place. */
    fun hasCardId(id: CardId): Boolean =
        db.rows("SELECT 1 FROM records WHERE kind='card' AND id=?", id.value).isNotEmpty()
    fun memos() = present(memoRecords())
    fun messages() = present(messageRecords())
    fun suggestions() = present(suggestionRecords())
    fun memo(id: MemoId): PersonalMemo? = text("memo", id.value)?.let { PersonalRows.memo(id, JSONArray(it)) }
    fun message(id: MessageId): PersonalMessage? = text("message", id.value)?.let { readMessage(id, JSONArray(it)) }
    fun cardBatches() = present(batchRecords())
    fun cardBatch(id: CardBatchId): CardBatch? = text("batch", id.value)?.let { PersonalRows.batch(id, JSONArray(it)) }
    fun suggestion(id: SuggestionId): CardSuggestion? = text("suggestion", id.value)?.let { PersonalRows.suggestion(id, JSONArray(it)) }

    override fun put(row: Card) = mutation {
        val previous = card(row.id)
        if (previous != row) {
            // A synchronized resurrection also invalidates the previous local deletion generation.
            if (previous == null) clearTrash(row.id)
            else if (previous.title != row.title || previous.folder != row.folder) rememberPath(previous)
            if (previous == null || previous.document != row.document || previous.purpose != row.purpose)
                write("card", row.id.value, PersonalRows.cardContents(row))
            if (previous == null || previous.title != row.title || previous.folder != row.folder || previous.updatedAt != row.updatedAt)
                db.execute("INSERT OR REPLACE INTO card_names(id,title,folder,updated) VALUES(?,?,?,?)",
                    row.id.value, row.title, row.folder, row.updatedAt.toString())
            if (previous?.attachments != row.attachments) setRefs("card", row.id.value, row.attachments)
            changed = true
        }
    }
    fun put(row: PersonalMemo) = write("memo", row.id.value, PersonalRows.encode(row))
    fun put(row: PersonalMessage) = mutation {
        write("message", row.id.value, PersonalRows.encode(row))
        setRefs("message", row.id.value, row.attachments)
    }
    fun put(row: CardSuggestion) = write("suggestion", row.id.value, PersonalRows.encode(row))
    fun put(row: CardBatch) = write("batch", row.id.value, PersonalRows.encode(row))

    /** Local legacy request fingerprints used paths, including paths this card has since vacated. */
    fun historicalCardPaths(id: CardId): List<String> = db.rows(
        "SELECT substr(id,length('card-link:path:')+1) FROM content_parts " +
            "WHERE kind='device' AND id GLOB 'card-link:path:*' AND part=0 AND body=?",id.value
    ).map { it.single() }

    private fun rememberPath(card: Card) {
        val key = "card-link:path:" + card.fullPath()
        if (meta(key) != null) return
        val owner = db.rows("SELECT id FROM card_names WHERE folder=? AND title=? LIMIT 2",card.folder,card.title).singleOrNull()
        if (owner?.single() == card.id.value) setMeta(key,card.id.value)
    }

    private fun currentCard(id: CardId, expectedRevision: String): Card {
        val current = card(id) ?: throw CardLifecycleException("not_found", "卡片不存在")
        if (current.lifecycleRevision() != expectedRevision)
            throw CardLifecycleException("version_conflict", "卡片在你读过之后被改了，重新读取后再改；不要用旧内容覆盖。")
        return current
    }

    private fun destination(card: Card, folder: String, title: String, restoring: Boolean): Card {
        val originalPath = card.folder == folder && card.title == title
        if (!originalPath) require(title == title.trim() && title !in setOf(".", "..") && folder.split('/').all { it == it.trim() }) { "卡片路径无效" }
        if (!restoring && originalPath) return card
        val moved = card.copy(folder = folder, title = title,
            updatedAt = maxOf(System.currentTimeMillis(), Math.addExact(card.updatedAt, 1L)))
        if (cardDestinationOccupied(card.id, folder, title))
            throw CardLifecycleException("path_conflict", "目标路径已有另一张卡片")
        return moved
    }

    fun cardDestinationOccupied(id: CardId, folder: String, title: String): Boolean =
        db.rows("SELECT 1 FROM card_names WHERE folder=? AND title=? AND id<>? LIMIT 1", folder, title, id.value).isNotEmpty()

    fun lifecycleReceipt(operationId: String): CardLifecycleReceipt? =
        db.rows("SELECT receipt FROM card_operations WHERE operation_id=?", operationId).singleOrNull()
            ?.let { JSONObject(it.single()) }?.takeUnless { it.has("status") }?.let { CardLifecycleReceipt.read(it) }

    fun tableEditReceipt(cardId: String, token: String): JSONObject? =
        db.rows("SELECT receipt FROM card_operations WHERE operation_id=?", "table:$cardId:$token")
            .singleOrNull()?.let { JSONObject(it.single()) }?.takeIf { it.optString("cardId")==cardId && it.optString("operationId")==token }

    private fun recordCardOperation(operationId: String, request: JSONArray,
                                    readReceipt: (String) -> JSONObject = { JSONObject(it) },
                                    work: () -> JSONObject): Pair<JSONObject, Boolean> = mutation {
        require(operationId.isNotBlank() && operationId.length <= 256 && operationId.none(Char::isISOControl)) { "操作编号无效" }
        val signature = PersonalWire.digest(request)
        val previous = db.rows("SELECT signature,receipt FROM card_operations WHERE operation_id=?", operationId).singleOrNull()
        if (previous != null) {
            if (previous[0] != signature) throw CardLifecycleException("operation_conflict", "操作编号已用于不同请求")
            return@mutation readReceipt(previous[1]) to false
        }
        val result = work()
        db.execute("INSERT INTO card_operations VALUES(?,?,?)",operationId,signature,result.toString())
        result to true
    }

    private fun cardOperation(operationId: String, request: JSONArray, work: () -> CardLifecycleReceipt): CardLifecycleReceipt =
        CardLifecycleReceipt.read(recordCardOperation(operationId, request) { work().toJson() }.first)

    /** Stores the editor's result in the same transaction as its mutation, including known rejections. */
    fun retryableCardWrite(operationId: String, request: JSONArray,
                           readReceipt: (String) -> JSONObject = { JSONObject(it) },
                           work: () -> JSONObject): Pair<JSONObject, Boolean> =
        recordCardOperation(operationId, request, readReceipt, work)

    fun moveCard(id: CardId, toFolder: String, toTitle: String, expectedRevision: String, operationId: String): CardLifecycleReceipt =
        cardOperation(operationId, JSONArray(listOf("move",id.value,toFolder,toTitle,expectedRevision))) {
            moveCardRecord(id, toFolder, toTitle, expectedRevision, operationId)
        }

    private fun moveCardRecord(id: CardId, toFolder: String, toTitle: String, expectedRevision: String,
                               operationId: String): CardLifecycleReceipt {
        val previous = currentCard(id, expectedRevision)
        val next = destination(previous, toFolder, toTitle, false)
        if (previous != next) {
            rememberPath(previous)
            // Neither document pages nor original/attachment rows are rewritten by a move.
            db.execute("UPDATE card_names SET folder=?,title=?,updated=? WHERE id=?", next.folder, next.title,
                next.updatedAt.toString(), id.value)
            changed = true
        }
        return CardLifecycleReceipt(operationId, "move", id, previous.fullPath(), next.fullPath(),
            expectedRevision, next.lifecycleRevision(), null)
    }

    /** Identity-level label update. A batch or sync may contain two independent cards with the same title. */
    fun renameCard(id: CardId, title: String): Card = mutation {
        val previous = card(id) ?: throw CardLifecycleException("not_found","卡片不存在")
        if (previous.title == title) return@mutation previous
        rememberPath(previous)
        val renamed = previous.copy(title = title, updatedAt = maxOf(System.currentTimeMillis(), Math.addExact(previous.updatedAt,1L)))
        db.execute("UPDATE card_names SET title=?,updated=? WHERE id=?", renamed.title,renamed.updatedAt.toString(),id.value)
        changed = true
        renamed
    }

    private fun verifyOriginals(row: Card) {
        for (hash in row.attachments.map { it.content }.distinct()) {
            try {
                db.copyOriginal(hash)
            } catch (error: Exception) {
                val missing = db.rows("SELECT 1 FROM originals WHERE hash=?", hash.value).isEmpty()
                throw CardLifecycleException("attachment_corrupt", if (missing) "卡片附件原件缺失" else "卡片附件原件校验失败")
                    .also { it.initCause(error) }
            }
        }
    }

    fun hasOriginal(hash: BlobHash): Boolean = db.rows("SELECT 1 FROM originals WHERE hash=?", hash.value).isNotEmpty()

    fun trashCard(id: CardId, expectedRevision: String, operationId: String): CardLifecycleReceipt =
        cardOperation(operationId, JSONArray(listOf("delete",id.value,expectedRevision))) {
            trashCardsRecord(listOf(id), mapOf(id to expectedRevision), operationId).single()
        }

    /**
     * Trashes every live card under a folder prefix in one transaction and returns one receipt.
     * The caller records the surrounding operation so a repeated operation ID returns this result
     * and the folder is never deleted twice.
     */
    fun trashFolder(folder: String, operationId: String, request: JSONArray,
                    before: () -> JSONObject? = { null }): JSONObject =
        recordCardOperation(operationId, request) {
            before()?.let { return@recordCardOperation it }
            val ids = cards().filter { CardNames.isWithin(it.fullPath(), folder) }.map { it.id }
            val receipts = trashCardsRecord(ids, emptyMap(), operationId)
            JSONObject().put("status", "deleted-folder").put("folder", folder)
                .put("count", receipts.size)
                .put("cardIds", JSONArray(receipts.map { it.cardId.value }))
                .put("trashIds", JSONArray(receipts.map { it.trashId }))
        }.first

    private fun trashCardsRecord(ids: List<CardId>, revisions: Map<CardId, String>,
                                 operationId: String): List<CardLifecycleReceipt> {
        val rows = ids.map { id ->
            currentCard(id, revisions[id] ?: card(id)?.lifecycleRevision()
                ?: throw CardLifecycleException("not_found", "卡片不存在"))
        }
        rows.forEach(::verifyOriginals)
        return rows.map { trashCardRecord(it, operationId) }
    }

    private fun trashCardRecord(id: CardId, expectedRevision: String, operationId: String): CardLifecycleReceipt =
        trashCardRecord(currentCard(id, expectedRevision).also(::verifyOriginals), operationId)

    private fun trashCardRecord(previous: Card, operationId: String): CardLifecycleReceipt {
        rememberPath(previous)
        val revision = previous.lifecycleRevision()
        val trashId = UUID.randomUUID().toString()
        db.execute("INSERT INTO card_trash(trash_id,card_id,path,revision,deleted_at) VALUES(?,?,?,?,?)",
            trashId, previous.id.value, previous.fullPath(), revision, System.currentTimeMillis().toString())
        // References live only in device-local, chunked trash. Content-addressed originals remain in SQLite.
        setText("card-trash", trashId, PersonalWire.card(previous).toString())
        remove("card", previous.id.value)
        db.execute("DELETE FROM card_names WHERE id=?", previous.id.value)
        return CardLifecycleReceipt(operationId, "delete", previous.id, previous.fullPath(), null, revision, null,
            trashId, previous.fullPath())
    }

    fun deleteCard(id: CardId) = mutation {
        val previous = card(id)
        if (previous == null) remove("card",id.value)
        else trashCard(id,previous.lifecycleRevision(),UUID.randomUUID().toString())
        Unit
    }

    fun trashedCard(trashId: String): TrashedCard? {
        val row = db.rows("SELECT card_id,revision,deleted_at FROM card_trash WHERE trash_id=?",trashId).singleOrNull() ?: return null
        val snapshot = PersonalWire.decodeCard(CardId(row[0]),JSONArray(checkNotNull(text("card-trash",trashId))))
        check(snapshot.lifecycleRevision() == row[1]) { "回收记录完整性校验失败" }
        return TrashedCard(trashId,snapshot,row[2].toLong())
    }

    fun trashInfo(trashId: String): TrashedCardInfo? =
        db.rows("SELECT card_id,path,deleted_at FROM card_trash WHERE trash_id=?",trashId).singleOrNull()?.let {
            TrashedCardInfo(trashId,CardId(it[0]),it[1],it[2].toLong())
        }

    fun trashIndex(): List<TrashedCardInfo> =
        db.rows("SELECT trash_id,card_id,path,deleted_at FROM card_trash ORDER BY deleted_at DESC,trash_id").map {
            TrashedCardInfo(it[0],CardId(it[1]),it[2],it[3].toLong())
        }

    fun trashedCards() = trashIndex().map { checkNotNull(trashedCard(it.trashId)) }

    private fun clearTrash(id: CardId) {
        val key = db.rows("SELECT trash_id FROM card_trash WHERE card_id=?",id.value).singleOrNull()?.single() ?: return
        setText("card-trash",key,null)
        db.execute("DELETE FROM card_trash WHERE trash_id=?",key)
    }

    fun restoreCard(trashId: String, operationId: String, toFolder: String? = null, toTitle: String? = null): CardLifecycleReceipt =
        cardOperation(operationId, JSONArray().put("restore").put(trashId).put(toFolder ?: JSONObject.NULL).put(toTitle ?: JSONObject.NULL)) {
            restoreCardRecord(trashId, operationId, toFolder, toTitle)
        }

    private fun restoreCardRecord(trashId: String, operationId: String, toFolder: String?, toTitle: String?): CardLifecycleReceipt {
        val entry = trashedCard(trashId) ?: throw CardLifecycleException("trash_not_found", "此删除回执已失效")
        val previous = entry.card
        if (db.rows("SELECT deleted FROM records WHERE kind='card' AND id=?", previous.id.value).singleOrNull()?.single() != "1")
            throw CardLifecycleException("version_conflict", "原卡已重新出现，无法按此回执恢复")
        val restored = destination(previous, toFolder ?: previous.folder, toTitle ?: previous.title, true)
        verifyOriginals(restored)
        put(restored)
        return CardLifecycleReceipt(operationId, "restore", restored.id, null, restored.fullPath(), null,
            restored.lifecycleRevision(), trashId, previous.fullPath())
    }

    /** Evaluates an editor lifecycle action inside retryableCardWrite. Its expected rejections precede all writes. */
    fun applyEditorLifecycle(action: String, operationId: String, id: CardId?, revision: String?,
                             trashId: String?, folder: String?, title: String?): JSONObject {
        val receipt = try {
            when (action) {
                "move" -> moveCardRecord(requireNotNull(id), requireNotNull(folder), requireNotNull(title),
                    requireNotNull(revision), operationId)
                "delete" -> trashCardRecord(requireNotNull(id), requireNotNull(revision), operationId)
                "restore" -> restoreCardRecord(requireNotNull(trashId), operationId, folder, title)
                else -> error("Unexpected lifecycle action: $action")
            }
        } catch (rejection: CardLifecycleException) {
            val status = when (rejection.code) {
                "not_found", "version_conflict", "path_conflict" -> rejection.code
                "trash_not_found" -> "not_found"
                else -> throw rejection
            }
            return JSONObject().put("status", status)
        }
        val status = when (action) {
            "move" -> "moved"
            "delete" -> "deleted"
            else -> "restored"
        }
        return JSONObject().put("status", status).put("cardId", receipt.cardId.value)
            .put("revision", receipt.afterRevision).put("path", receipt.toPath).put("trashId", receipt.trashId)
    }
    fun deleteMemo(id: MemoId) = remove("memo", id.value)
    fun deleteMessage(id: MessageId) = remove("message", id.value)
    fun deleteSuggestion(id: SuggestionId) = remove("suggestion", id.value)
    fun deleteCardBatch(id: CardBatchId) = remove("batch", id.value)

    fun preferences(): PersonalPreferences = text("setting", "preferences")?.let { PersonalRows.preferences(JSONArray(it)) } ?: PersonalPreferences()
    fun sharingPolicy(): SharingPolicy = text("setting", "sharing")?.let { PersonalRows.policy(JSONArray(it)) } ?: SharingPolicy()
    fun setPreferences(preferences: PersonalPreferences) = mutation {
        if (preferences == preferences()) return@mutation
        setText("setting", "preferences", PersonalRows.encode(preferences).toString())
        changed = true
    }
    fun setSharingPolicy(policy: SharingPolicy) = mutation {
        if (policy == sharingPolicy()) return@mutation
        setText("setting", "sharing", PersonalRows.encode(policy).toString())
        changed = true
    }

    private fun conflicts() = records("conflict", { it }, PersonalRows::conflict)
        .mapValues { (_, record) -> (record as Record.Present).value }

    fun catalog() = PersonalSnapshot(libraryId, cardRecords(), memoRecords(), messageRecords(), suggestionRecords(),
        preferences(), sharingPolicy(), conflicts = conflicts(), batches = batchRecords()).also { it.validateRecords() }

    fun snapshot(): PersonalSnapshot {
        val state = catalog()
        return state.copy(blobs = state.referencedBlobs().associateWith(::blob)).also { it.validate() }
    }

    private fun <K,T> install(existing: Map<K,Record<T>>, incoming: Map<K,Record<T>>, put: (T) -> Unit, delete: (K) -> Unit) {
        require(incoming.keys.containsAll(existing.keys)) { "A missing record cannot delete an object" }
        incoming.forEach { (id, record) ->
            if (existing[id] != record) when (record) {
                is Record.Present -> put(record.value)
                Record.Deleted -> delete(id)
            }
        }
    }

    /** The caller merges against the current snapshot in this transaction before installing a result. */
    fun replace(incoming: PersonalSnapshot) = mutation {
        require(incoming.libraryId == libraryId) { "Personal library mismatch" }
        incoming.validate()
        incoming.blobs.forEach { (hash, blob) ->
            if (db.rows("SELECT 1 FROM originals WHERE hash=?", hash.value).isEmpty()) {
                check(blob.open().use(::putBlob) == hash)
            }
        }
        replaceCatalog(incoming)
    }

    internal fun replaceCatalog(incoming: PersonalSnapshot) = mutation {
        require(incoming.libraryId == libraryId)
        incoming.validateRecords()
        val existingCards = cardRecords()
        // Bind departed paths while the old names are still intact. Other incoming cards can
        // claim those paths in this same transaction, in any order.
        for ((id, record) in existingCards) {
            if (record !is Record.Present) continue
            val replacement = incoming.cards[id] as? Record.Present
            val card = record.value
            if (replacement == null || replacement.value.title != card.title || replacement.value.folder != card.folder)
                rememberPath(card)
        }
        install(existingCards, incoming.cards, ::put, ::deleteCard)
        install(memoRecords(), incoming.memos, ::put, ::deleteMemo)
        install(messageRecords(), incoming.messages, ::put, ::deleteMessage)
        install(suggestionRecords(), incoming.suggestions, ::put, ::deleteSuggestion)
        install(batchRecords(), incoming.batches, ::put, ::deleteCardBatch)
        setPreferences(incoming.preferences)
        setSharingPolicy(incoming.sharingPolicy)
        val currentConflicts = conflicts()
        require(incoming.conflicts.keys.containsAll(currentConflicts.keys))
        incoming.conflicts.forEach { (key, value) ->
            if (currentConflicts[key] != value) write("conflict", key, PersonalRows.encode(value))
        }
    }
}
