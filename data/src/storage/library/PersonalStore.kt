package com.mindtravel.reduction.data.storage.library

import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.runtime.api.storage.LedgerConnection
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList

/** All personal writes, including installation of a verified exchange, use a single SQLite transaction. */
class PersonalStore(private val connection: LedgerConnection, initialLibraryId: LibraryId = LibraryId.new()) : com.mindtravel.reduction.runtime.api.materials.WorkspaceCardStore, AutoCloseable {
    override fun lifecycleRevision(card: Card) = card.lifecycleRevision()
    override fun <T> withCardTransaction(action: com.mindtravel.reduction.runtime.api.materials.CardPublishTransaction.() -> T): T = transaction { action(this) }
    companion object { const val CURRENT_SCHEMA_VERSION = 3 }

    private val active = ThreadLocal<PersonalTransaction>()
    private val observers = CopyOnWriteArrayList<() -> Unit>()
    private val hasSqlJson: Boolean
    @Volatile private var modelSettingsCipher: PersonalModelSettingsCipher? = null

    /** Bind the host-owned key before sync; equivalent new cipher instances may reopen the same store. */
    @Synchronized fun bindModelSettingsCipher(cipher: PersonalModelSettingsCipher) {
        val current = modelSettingsCipher
        if (current != null && current !== cipher) {
            val challenge = "reduction-model-settings-rebind:" + java.util.UUID.randomUUID()
            val sameKey = try {
                cipher.open(current.seal(challenge)) == challenge && current.open(cipher.seal(challenge)) == challenge
            } catch (_: Exception) { false }
            if (!sameKey) throw ModelSettingsException("cipher_mismatch", "本机模型设置密码器不匹配；原绑定已保留")
        }
        modelSettingsCipher = cipher
    }

    init {
        hasSqlJson = connection.transaction { db ->
            val version = db.rows("PRAGMA user_version").single().single().toInt()
            if (version == 0) {
                require(db.rows("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name <> 'android_metadata'").isEmpty()) {
                    "The selected database already holds another application's data"
                }
                db.execute("CREATE TABLE personal_library(singleton INTEGER PRIMARY KEY CHECK(singleton=1), id TEXT NOT NULL)")
                db.execute("INSERT INTO personal_library VALUES(1,?)", initialLibraryId.value)
                db.execute("CREATE TABLE records(kind TEXT NOT NULL,id TEXT NOT NULL,deleted INTEGER NOT NULL CHECK(deleted IN (0,1)),PRIMARY KEY(kind,id))")
                db.execute("CREATE TABLE content_parts(kind TEXT NOT NULL,id TEXT NOT NULL,part INTEGER NOT NULL,body TEXT NOT NULL,PRIMARY KEY(kind,id,part))")
                db.execute("CREATE TABLE card_names(id TEXT PRIMARY KEY NOT NULL,title TEXT NOT NULL,folder TEXT NOT NULL,updated INTEGER NOT NULL)")
                db.execute("CREATE INDEX cards_by_title ON card_names(title)")
                db.execute("CREATE TABLE originals(hash TEXT PRIMARY KEY NOT NULL,size INTEGER NOT NULL)")
                db.execute("CREATE TABLE original_parts(hash TEXT NOT NULL,part INTEGER NOT NULL,encoded TEXT NOT NULL,PRIMARY KEY(hash,part))")
                db.execute("CREATE TABLE attachments(owner_kind TEXT NOT NULL,owner_id TEXT NOT NULL,id TEXT NOT NULL,filename TEXT NOT NULL,mime TEXT NOT NULL,hash TEXT NOT NULL,position INTEGER NOT NULL,PRIMARY KEY(owner_kind,owner_id,id),UNIQUE(owner_kind,owner_id,position))")
                db.execute("CREATE INDEX attachment_ids ON attachments(id)")
                db.execute("PRAGMA application_id=1347176770")
            } else {
                require(version == CURRENT_SCHEMA_VERSION && db.rows("PRAGMA application_id").single().single() == "1347176770") {
                    "Unsupported personal library database"
                }
            }
            if (version == 0) {
                db.execute("CREATE TABLE card_trash(trash_id TEXT PRIMARY KEY,card_id TEXT NOT NULL UNIQUE,path TEXT NOT NULL,revision TEXT NOT NULL,deleted_at INTEGER NOT NULL)")
                db.execute("CREATE TABLE card_operations(operation_id TEXT PRIMARY KEY,signature TEXT NOT NULL,receipt TEXT NOT NULL)")
                db.execute("CREATE TABLE transfer_objects(scope TEXT NOT NULL,hash TEXT NOT NULL,next INTEGER NOT NULL DEFAULT 0,verified INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(scope,hash))")
                db.execute("CREATE TABLE transfer_parts(scope TEXT NOT NULL,hash TEXT NOT NULL,part INTEGER NOT NULL,encoded TEXT NOT NULL,PRIMARY KEY(scope,hash,part))")
                db.execute("PRAGMA user_version=3")
            }
            // Older Android SQLite versions ignore this pragma and use the paged reader.
            db.rows("PRAGMA function_list").any { it.first() == "json_valid" }
        }
    }

    /** Invoked once, after commit. Failed or device-metadata-only transactions do not publish an event. */
    fun observe(observer: () -> Unit): AutoCloseable {
        observers.add(observer)
        return AutoCloseable { observers.remove(observer) }
    }

    fun <T> transaction(work: PersonalTransaction.() -> T): T = runTransaction(write = false, work)

    /**
     * Begin a write transaction up front. Use for a body that has effects outside the database
     * before its first write, because a deferred upgrade may otherwise run that body twice.
     */
    fun <T> writeTransaction(work: PersonalTransaction.() -> T): T = runTransaction(write = true, work)

    private fun <T> runTransaction(write: Boolean, work: PersonalTransaction.() -> T): T {
        active.get()?.let { nested ->
            return try {
                nested.work()
            } catch (failure: Throwable) {
                nested.rollbackOnly = true
                throw failure
            }
        }
        var changed = false
        val body: (com.mindtravel.reduction.runtime.api.storage.LedgerSql) -> T = { db ->
            val tx = PersonalTransaction(db) { modelSettingsCipher }
            active.set(tx)
            try {
                val value = tx.work()
                check(!tx.rollbackOnly) { "A nested personal library change failed" }
                changed = tx.changed
                value
            } finally {
                tx.finish()
                active.remove()
            }
        }
        val result = if (write) connection.writeTransaction(body) else connection.transaction(body)
        if (changed) observers.forEach { runCatching(it) }
        return result
    }

    val libraryId: LibraryId get() = transaction { libraryId }
    fun snapshot(): PersonalSnapshot = transaction { snapshot() }
    override fun cards(): List<Card> = transaction { cards() }
    fun cardDirectory(): List<CardDirectoryEntry> = transaction { cardDirectory(hasSqlJson) }
    fun card(id: CardId): Card? = transaction { card(id) }
    fun findByTitle(title: String): List<Card> = transaction { findByTitle(title) }
    fun listAttachments(id: CardId): List<AttachmentRef> = transaction { listAttachments(id) }
    fun attachment(id: AttachmentId): AttachmentRef? = transaction { attachment(id) }
    fun attach(cardId: CardId, filename: String, mediaType: String, input: InputStream): AttachmentRef =
        transaction { attach(cardId, filename, mediaType, input) }
    fun renameCard(id: CardId, title: String): Card = transaction { renameCard(id, title) }
    fun deleteCard(id: CardId) = transaction { deleteCard(id) }

    fun lifecycleReceipt(operationId: String) = transaction { lifecycleReceipt(operationId) }
    fun trashedCards() = transaction { trashedCards() }
    fun trashedCard(trashId: String) = transaction { trashedCard(trashId) }
    fun moveCard(id: CardId, toFolder: String, toTitle: String, expectedRevision: String, operationId: String) =
        transaction { moveCard(id, toFolder, toTitle, expectedRevision, operationId) }
    fun trashCard(id: CardId, expectedRevision: String, operationId: String) =
        transaction { trashCard(id, expectedRevision, operationId) }
    fun trashFolder(folder: String, operationId: String,
                    request: org.json.JSONArray = org.json.JSONArray(listOf("delete-folder", folder))) =
        transaction { trashFolder(folder, operationId, request) }
    fun restoreCard(trashId: String, operationId: String, toFolder: String? = null, toTitle: String? = null) =
        transaction { restoreCard(trashId, operationId, toFolder, toTitle) }

    /** Originals are content-addressed. Each read loads at most one bounded SQLite row. */
    override fun openOriginal(id: AttachmentId): InputStream {
        val ref = requireNotNull(attachment(id)) { "Unknown attachment" }
        return OriginalInputStream(ref.content) { part -> transaction { originalPart(ref.content, part) } }
    }

    /** Export immutable content with one SQLite cursor and a verified digest. */
    fun copyOriginal(hash: BlobHash, output: java.io.OutputStream) = transaction { copyOriginal(hash,output) }

    /** Closes the underlying ledger after all owners have stopped using it. */
    override fun close() = connection.close()

    fun preferences(): PersonalPreferences = transaction { preferences() }
    fun sharingPolicy(): SharingPolicy = transaction { sharingPolicy() }
    fun memos(): List<PersonalMemo> = transaction { memos() }
    fun messages(): List<PersonalMessage> = transaction { messages() }
    fun suggestions(): List<CardSuggestion> = transaction { suggestions() }
}
