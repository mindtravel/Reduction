package com.mindtravel.reduction.plugin.standard.chat.history

import com.mindtravel.reduction.plugin.standard.chat.context.ContextCheckpoint
import com.mindtravel.reduction.runtime.api.card.CardLinks
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.AttachmentId

import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.runtime.api.workflow.OriginAttachment
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.PersonalTransaction
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** User-visible messages live in the personal library. Routing and retry data stay device-local. */
class HistoryRepository(private val store: PersonalStore, checkpointFile: File,
    private val diagnosticsProvider: () -> com.mindtravel.reduction.logging.diagnostics.DiagnosticLog? = { com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current }) {
    enum class SaveResult { SAVED, FAILED }
    enum class VoiceSaveResult { SAVED, ALREADY_SAVED, CONFLICT, CLEARED, FAILED }
    data class VoiceSubmission(val id: String, val signature: String) {
        init {
            require(id.length in 1..128 && id.isNotBlank() && id.none(Char::isISOControl))
            require(signature.matches(Regex("[0-9a-f]{64}")))
        }
        private val key = key(id)
        val messageId = "voice-$key"
        internal val receiptKey = "history.voice.receipt.$key"
        internal companion object {
            fun key(id: String) = java.security.MessageDigest.getInstance("SHA-256")
                .digest(id.encodeToByteArray(throwOnInvalidSequence = true)).joinToString("") { "%02x".format(it) }
        }
    }
    internal val checkpoint = ContextCheckpoint(checkpointFile)
    private val digestCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

    data class Original(val name: String, val mime: String, val bytes: ByteArray)
    data class Entry(val id: String, val role: String, val content: String, val at: Long,
                     val shown: String? = null,
                     val authoredText: String? = null, val originals: List<Original> = emptyList(),
                     val speech: String? = null, val spoken: String? = null,
                     val attachments: List<OriginAttachment> = emptyList(), val merged: Boolean = false,
                     val cards: List<CardLinks.Link> = emptyList(),
                     val undos: List<CardLinks.Undo> = emptyList(),
                     val pointerContext: String? = null, val failed: Boolean = false) {
        init {
            require(id.isNotBlank() && role in setOf("user", "assistant"))
        }
        val visible: String get() = shown ?: content
        internal fun persisted() = copy(originals = emptyList(), authoredText = null, attachments = emptyList())
    }
    data class DeliveryIdentity(val deliveryId: String, val originMessageId: String, val originAt: Long,
                                val targetSource: String?, val recipientSource: String?, val expectedLibraryId: String? = null) {
        init {
            require(deliveryId.isNotBlank() && originMessageId.isNotBlank() && originAt > 0)
            require(expectedLibraryId == null || expectedLibraryId.isNotBlank())
        }
        internal val lineId get() = WorkspaceDeliveryNaming.resultLineId(deliveryId)
        internal val receiptKey get() = "history.workspace.delivery.v1." +
            com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.digest(JSONArray(listOf(deliveryId, recipientSource)).toString())
        internal fun matches(value: JSONObject, currentLibrary: String): Boolean =
            value.optString("libraryId") == currentLibrary &&
                value.optString("originMessageId") == originMessageId && value.optLong("originAt", -1) == originAt &&
                value.optString("targetSource") == targetSource.orEmpty() &&
                value.optString("recipientSource") == recipientSource.orEmpty()
        internal fun value(currentLibrary: String) = JSONObject().put("libraryId", currentLibrary)
            .put("originMessageId", originMessageId).put("originAt", originAt)
            .put("targetSource", targetSource.orEmpty()).put("recipientSource", recipientSource.orEmpty())
    }
    data class Snapshot(val entries: List<Entry>, val clearedAt: Long, val workspaceDeliveryReceipts: Set<String>,
                        val delivery: DeliveryIdentity? = null) {
        init { require(entries.map { it.id }.toSet().size == entries.size) { "重复的消息 ID" } }
    }

    interface Writer {
        fun save(snapshot: Snapshot, clear: Boolean, diagnosticEvents: List<JSONObject> = emptyList()): SaveResult
        fun saveVoice(snapshot: Snapshot, submission: VoiceSubmission, diagnosticEvents: List<JSONObject> = emptyList()): VoiceSaveResult
    }

    /** This device's conversation identity is stable across process restarts and never synced. */
    fun diagnosticConversationId(): String = store.transaction {
        meta("diagnostics.conversation.v2") ?: java.util.UUID.randomUUID().toString().also {
            setMeta("diagnostics.conversation.v2", it)
        }
    }

    private fun PersonalTransaction.queueDiagnostics(events: List<JSONObject>) {
        if (events.isEmpty()) return
        val pending = JSONObject(meta(DIAGNOSTIC_OUTBOX) ?: "{}")
        var sequence = meta("diagnostics.outbox.sequence.v2")?.toLong() ?: 0L
        for (event in events) {
            val id = event.getString("eventId")
            val previous = meta("diagnostics.receipt.v2." + id)?.let(::JSONObject)
            check(previous == null || com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.samePreparedFacts(previous,event)) { "Conflicting diagnostic transaction identity" }
            if (!pending.has(id)) pending.put(id, JSONObject().put("sequence", ++sequence).put("event", event))
            // This receipt is committed with the history, and survives successful outbox delivery.
            setMeta("diagnostics.receipt.v2." + id, event.toString())
            val refs = event.optJSONObject("businessRefs")
            refs?.optString("messageId")?.takeIf(String::isNotBlank)?.let { messageId ->
                setMeta("diagnostics.message.v2." + messageId, refs.toString())
            }
        }
        setMeta(DIAGNOSTIC_OUTBOX, pending.toString())
        setMeta("diagnostics.outbox.sequence.v2", sequence.toString())
    }

    /** Publish committed facts only. A failed write leaves the local transaction outbox intact. */
    internal fun diagnosticLog() = diagnosticsProvider()
    internal fun diagnosticMessageRefs(messageId: String): JSONObject? = store.transaction {
        meta("diagnostics.message.v2." + messageId)?.let(::JSONObject)
    }

    fun drainDiagnostics(log: com.mindtravel.reduction.logging.diagnostics.DiagnosticLog? = diagnosticsProvider()): Int {
        if (log == null) return 0
        return try {
            val pending = store.transaction { JSONObject(meta(DIAGNOSTIC_OUTBOX) ?: "{}") }
            var delivered = 0
            val ids = pending.keys().asSequence().toList().sortedBy { pending.getJSONObject(it).getLong("sequence") }
            for (id in ids) {
                val event = pending.getJSONObject(id).getJSONObject("event")
                if (log.publish(event) == null) break
                store.transaction {
                    val current = JSONObject(meta(DIAGNOSTIC_OUTBOX) ?: "{}")
                    val currentEvent = current.optJSONObject(id)?.optJSONObject("event")
                    if (currentEvent != null && com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.samePreparedFacts(currentEvent,event)) {
                        current.remove(id)
                        setMeta(DIAGNOSTIC_OUTBOX, current.takeIf { it.length() > 0 }?.toString())
                    }
                }
                delivered++
            }
            delivered
        } catch (_: Exception) { 0 }
    }

    internal fun pendingDiagnosticEvents(): List<JSONObject> = store.transaction {
        val pending = JSONObject(meta(DIAGNOSTIC_OUTBOX) ?: "{}")
        pending.keys().asSequence().map { pending.getJSONObject(it) }.sortedBy { it.getLong("sequence") }
            .map { it.getJSONObject("event") }.toList()
    }

    fun diagnosticEvidence(request: JSONObject): JSONObject = store.transaction {
        if (request.optString("eventType") == "conversation.submission.finished" && request.optJSONObject("data")?.optString("result") == "duplicate") {
            val data = request.getJSONObject("data")
            val refs = request.getJSONObject("businessRefs")
            val messageId = data.optString("messageId")
            if (!messageId.matches(Regex("voice-[a-f0-9]{64}")) || refs.optString("originMessageId") != messageId ||
                data.optString("receiptResult") != VoiceSaveResult.ALREADY_SAVED.name) return@transaction JSONObject().put("verified", false)
            val stored = meta("history.voice.receipt." + messageId.removePrefix("voice-"))?.split('\n')
            val originalRefs = meta("diagnostics.message.v2." + messageId)?.let(::JSONObject)
            val sameConversation = originalRefs == null || originalRefs.optString("conversationId") == refs.optString("conversationId")
            val verified = stored?.size == 2 && stored[1] == data.optString("submissionSignature") && sameConversation
            return@transaction JSONObject().put("verified", verified).apply {
                if (verified) put("evidence", JSONObject().put("kind", "original_voice_submission_receipt")
                    .put("messageId", messageId).put("signature", stored!![1]).put("receiptEpoch", stored[0].toLong())
                    .put("currentEpoch", voiceEpoch()).put("messagePresentNow", message(MessageId(messageId)) != null))
            }
        }
        val id = request.getString("eventId")
        val saved = meta("diagnostics.receipt.v2." + id)?.let(::JSONObject)
        val expected = request.optJSONObject("dataRef")?.optString("sha256")
        val record = request.optJSONObject("record")
        var verified = saved != null && saved.optString("eventType") == request.optString("eventType") &&
            !expected.isNullOrBlank() && saved.optJSONObject("dataRef")?.optString("sha256") == expected &&
            record != null && com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.sameCommittedFacts(saved,record)
        if (verified && request.optString("eventType") == "notification.closed") {
            val refs = request.getJSONObject("businessRefs")
            val data = request.getJSONObject("data")
            val key = "diagnostics.notification.closed.v2." + com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.digest(
                JSONArray(listOf(refs.getString("deliveryId"), refs.optString("recipientSource").takeIf(String::isNotBlank))).toString())
            val receipt = meta(key)?.let(::JSONObject)
            val events = receipt?.optJSONArray("eventIds")
            verified = data.optString("reason") == "cleared" && receipt != null &&
                events != null && (0 until events.length()).any { events.optString(it) == id } &&
                receipt.optString("originMessageId") == refs.optString("originMessageId") &&
                receipt.optString("targetSource") == refs.optString("targetSource") &&
                receipt.optString("recipientSource") == refs.optString("recipientSource") &&
                receipt.getLong("originAt") == data.optLong("originAt", -1) &&
                receipt.getLong("clearedAt") == data.optLong("clearedAt", -1) &&
                receipt.getLong("originAt") <= receipt.getLong("clearedAt")
        }
        JSONObject().put("verified", verified).apply {
            if (verified) put("evidence", JSONObject().put("kind",
                if (request.optString("eventType").startsWith("draft.")) "browser_storage_observation_receipt" else "personal_transaction_receipt")
                .put("eventId", id).put("dataRef", saved!!.getJSONObject("dataRef")))
        }
    }

    fun diagnosticObservationStatus(eventId: String, fingerprint: String): Boolean? = store.transaction {
        meta("diagnostics.receipt.v2." + eventId)?.let(::JSONObject)?.getJSONObject("businessRefs")
            ?.optString("browserEventFingerprint")?.let { it == fingerprint }
    }

    fun recordDraftObservations(events: List<JSONObject>): Boolean = try {
        require(events.map { it.getString("eventType") }.let { types -> types.size == 3 && types.first() == "trace.started" &&
            types[1] in setOf("draft.saved", "draft.restored", "draft.failed") && types.last() == "trace.finished" })
        store.transaction { queueDiagnostics(events) }
        drainDiagnostics()
        true
    } catch (_: Exception) { false }

    /** Clearing is a user business decision. Read the committed cutoff again inside the receipt transaction. */
    fun recordClearedNotification(deliveryId: String, originMessageId: String, originAt: Long, targetSource: String?,
                                  recipientSource: String?, expectedLibraryId: String? = null, prepare: (Long) -> List<JSONObject>): Boolean = try {
        // prepare() stores diagnostic evidence outside SQLite before the first write.
        val recorded = store.writeTransaction {
            if (expectedLibraryId != null && expectedLibraryId != libraryId.value) return@writeTransaction false
            val identity = DeliveryIdentity(deliveryId, originMessageId, originAt, targetSource, recipientSource, expectedLibraryId)
            val saved = meta(identity.receiptKey)?.let(::JSONObject)
            if (saved != null && !identity.matches(saved, libraryId.value)) return@writeTransaction false
            val key = "diagnostics.notification.closed.v2." + com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.digest(
                JSONArray(listOf(deliveryId, recipientSource)).toString())
            val prior = meta(key)?.let(::JSONObject)
            if (prior != null) return@writeTransaction prior.getString("originMessageId") == originMessageId && prior.getLong("originAt") == originAt &&
                prior.optString("targetSource") == targetSource.orEmpty() && prior.optString("recipientSource") == recipientSource.orEmpty() &&
                (expectedLibraryId == null || prior.optString("libraryId") == expectedLibraryId)
            val cutoff = JSONObject(meta("history.header") ?: "{}").optLong("clearedAt")
            if (originAt <= 0 || originAt > cutoff) false
            else {
                val events = prepare(cutoff)
                require(events.all { it.getString("eventType") == "notification.closed" })
                queueDiagnostics(events)
                setMeta(key, JSONObject().put("libraryId",libraryId.value).put("originMessageId",originMessageId).put("originAt",originAt).put("clearedAt",cutoff)
                    .put("targetSource",targetSource.orEmpty()).put("recipientSource",recipientSource.orEmpty())
                    .put("eventIds",JSONArray(events.map { it.getString("eventId") })).toString())
                true
            }
        }
        if (recorded) drainDiagnostics()
        recorded
    } catch (_: Exception) { false }

    /** Read committed device facts; never infer a save from a queued event or an in-memory line. */
    fun workspaceDeliveryReceipt(deliveryId: String, originMessageId: String, originAt: Long, targetSource: String?,
                                 recipientSource: String?, expectedLibraryId: String? = null): JSONObject? = store.transaction {
        val identity = DeliveryIdentity(deliveryId, originMessageId, originAt, targetSource, recipientSource, expectedLibraryId)
        val currentLibrary = libraryId.value
        if (expectedLibraryId != null && expectedLibraryId != currentLibrary) return@transaction null
        val header = JSONObject(meta("history.header") ?: "{}")
        val closedKey = "diagnostics.notification.closed.v2." +
            com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.digest(JSONArray(listOf(deliveryId, recipientSource)).toString())
        val closed = meta(closedKey)?.let(::JSONObject)
        if (closed != null && identity.matches(closed, currentLibrary) &&
            closed.getLong("clearedAt") >= originAt && header.optLong("clearedAt") >= closed.getLong("clearedAt"))
            return@transaction JSONObject().put("outcome", "cleared").put("clearedAt", closed.getLong("clearedAt"))
        val saved = meta(identity.receiptKey)?.let(::JSONObject) ?: return@transaction null
        if (!identity.matches(saved, currentLibrary)) return@transaction null
        // A previous exact save plus the committed user cutoff also proves closure.
        // This lets a paired mirror observe clearing without replaying a desktop delivery.
        if (originAt <= header.optLong("clearedAt"))
            return@transaction JSONObject().put("outcome", "cleared").put("clearedAt", header.getLong("clearedAt"))
        val receipts = WorkspaceDeliveryNaming.receipts(header)
        val lineId = receipts.firstOrNull { WorkspaceDeliveryNaming.matches(identity.deliveryId, it) } ?: return@transaction null
        val row = JSONObject(meta("history.results") ?: "{}").optJSONObject(lineId) ?: return@transaction null
        val text = row.opt("content") as? String ?: return@transaction null
        if (row.optString("id") != lineId || row.optString("role") != "assistant" ||
            text.isBlank() || saved.opt("displayed") != text) return@transaction null
        JSONObject().put("outcome", "saved").put("displayed", text)
    }

    private companion object { const val DIAGNOSTIC_OUTBOX = "diagnostics.outbox.v2" }

    private fun PersonalTransaction.voiceEpoch(): Long = meta("history.voice.epoch")?.toLong()?.also { require(it >= 0) } ?: 0L

    private fun PersonalTransaction.lookupVoiceReceipt(submission: VoiceSubmission): VoiceSaveResult? {
        val stored = meta(submission.receiptKey) ?: return null
        val parts = stored.split('\n')
        check(parts.size == 2 && parts[1].matches(Regex("[0-9a-f]{64}"))) { "Invalid voice submission receipt" }
        if (parts[1] != submission.signature) return VoiceSaveResult.CONFLICT
        return if (parts[0].toLong() != voiceEpoch() || message(MessageId(submission.messageId)) == null)
            VoiceSaveResult.CLEARED else VoiceSaveResult.ALREADY_SAVED
    }

    /** Small local receipts survive a history clear and are excluded from personal sync/export. */
    fun voiceStatus(submission: VoiceSubmission): VoiceSaveResult? = store.transaction { lookupVoiceReceipt(submission) }
    data class SavedSkillTurn(val imageHash: String?, val answer: String?)

    fun savedSkillTurn(id: String): SavedSkillTurn? = store.transaction {
        val key = VoiceSubmission.key(id)
        val receipt = meta("history.voice.receipt.$key") ?: return@transaction null
        if (receipt.substringBefore('\n') != voiceEpoch().toString()) return@transaction SavedSkillTurn(null,null)
        val original = message(MessageId("voice-$key"))?.attachments?.singleOrNull()
            ?: return@transaction SavedSkillTurn(null,null)
        val answer = message(MessageId("skill-reply-$id"))?.takeIf { it.role == "assistant" }?.content
        SavedSkillTurn(original.content.value,answer)
    }

    private fun tieOrder(entries: List<Entry>) = JSONObject().apply {
        entries.groupBy { it.at }.values.filter { it.size > 1 }.forEach { group ->
            group.forEachIndexed { rank, row -> put(row.id, rank) }
        }
    }

    private fun PersonalTransaction.writeEntry(row: Entry, previous: Entry?) {
        val id = MessageId(row.id)
        val privateKey = "history.local." + row.id
        if (WorkspaceDeliveryNaming.isResultLine(row.id)) {
            val results = JSONObject(meta("history.results") ?: "{}")
            val entry = JSONObject().put("id", row.id).put("role", row.role)
                .put("content", row.content).put("at", row.at)
                .putOpt("speech", row.speech).putOpt("spoken", row.spoken)
            if (row.cards.isNotEmpty()) entry.put("cards", CardLinks.linksJson(row.cards))
            if (row.undos.isNotEmpty()) entry.put("undos", CardLinks.undosJson(row.undos))
            results.put(row.id, entry)
            setMeta("history.results", results.toString())
            return
        }
        val existing = message(id)
        if (previous != null && existing?.content != previous.visible) return
        val extra = JSONObject()
        if (row.visible != row.content) extra.put("modelContent", row.content)
        if (extra.length() > 0) extra.put("visible", row.visible)
        setMeta(privateKey, extra.takeIf { it.length() > 0 }?.toString())
        setMeta("history.speech." + row.id, row.speech)
        setMeta("history.spoken." + row.id, row.spoken)
        setMeta("history.merged." + row.id, if (row.merged) "1" else null)
        setMeta("history.failed." + row.id, if (row.failed) "1" else null)
        setMeta("history.cards." + row.id, if (row.cards.isEmpty()) null else CardLinks.linksJson(row.cards).toString())
        setMeta("history.undos." + row.id, if (row.undos.isEmpty()) null else CardLinks.undosJson(row.undos).toString())
        val attachments = existing?.attachments?.takeIf { it.isNotEmpty() } ?: row.originals.map { original ->
            require(original.name.isNotBlank() && original.name !in setOf(".", "..") &&
                original.name.none { it == '/' || it == '\\' || it.isISOControl() }) { "消息附件文件名无效" }
            AttachmentRef(AttachmentId.new(), original.name, original.mime, putBlob(original.bytes.inputStream()))
        }
        val next = PersonalMessage(id, row.role, row.visible, row.at, attachments, row.pointerContext)
        if (existing != next) put(next)
    }

    fun original(messageId: String, attachmentId: String): Pair<String, java.io.InputStream>? {
        val message = store.transaction { message(MessageId(messageId)) } ?: return null
        val ref = message.attachments.find { it.id.value == attachmentId } ?: return null
        return ref.mediaType to store.openOriginal(ref.id)
    }

    /** Capture identities from the saved message, never from model-supplied tool arguments. */
    internal fun dispatchOrigin(messageId: String, at: Long): DispatchOrigin = store.transaction {
        val saved = requireNotNull(message(MessageId(messageId))) { "原消息不存在，请重新发送附件" }
        check(saved.role == "user" && saved.at == at) { "原消息身份已变化" }
        DispatchOrigin(messageId, at, saved.attachments.map {
            OriginAttachment(it.id.value, it.filename, it.mediaType, it.content.value)
        },libraryId=libraryId.value,conversationId=com.mindtravel.reduction.runtime.api.workflow.ASSISTANT_MAIN_CONVERSATION)
    }

    /** Models see file identities; workspace agents read the originals through their own tools. */
    internal fun attachmentManifest(origin: DispatchOrigin): Lazy<String> = lazy {
        check(origin.attachments.isNotEmpty()) { "消息附件无法读取" }
        "附件原件已随消息保存。以下是文件清单，尚未读取正文；委派工作区时只有你在 send_request 的 " +
            "attachments 里点名的文件才会随单送过去（用 ref 写成清单里的 id），没点名的不送。" +
            "工作区的 Agent 使用 Bash 按需读取原件。不能仅凭文件名声称已经读过文件。附件清单（JSON）：\n" +
            JSONObject().put("messageId",origin.messageId).put("files",origin.attachmentsJson())
    }

    /** Add attachment labels at the Web boundary, after the typed history has been rendered. */
    fun addAttachmentInfo(transcript: JSONArray): JSONArray = store.transaction {
        for (index in 0 until transcript.length()) {
            val row = transcript.getJSONObject(index)
            val id = row.getString("id")
            meta("diagnostics.message.v2." + id)?.let(::JSONObject)?.let { refs ->
                if (refs.optString("conversationId").isNotBlank() && refs.optString("originMessageId").isNotBlank()) {
                    val content = row.getString("content")
                    val cached = digestCache[id]
                    val digest = if (cached != null && cached.first == content) cached.second else
                        com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.digest(content).also {
                            if (digestCache.size > 512) digestCache.clear()
                            digestCache[id] = content to it
                        }
                    row.put("diagnostic", JSONObject().put("conversationId", refs.getString("conversationId"))
                        .put("originMessageId", refs.getString("originMessageId"))
                        .put("contentDigest", digest))
                }
            }
            val attachments = message(MessageId(id))?.attachments.orEmpty()
            if (attachments.isNotEmpty()) row.put("attachments", JSONArray(attachments.map {
                JSONObject().put("id", it.id.value).put("name", it.filename).put("mime", it.mediaType)
            }))
        }
        transcript
    }

    /** Only an explicit clear sets this marker, in the same transaction as the message tombstones. */
    fun finishJournalClear(journal: PersonalLog?): Boolean {
        if (journal == null) return true
        return try {
            val cutoff = store.transaction { meta("history.pendingJournalClear") } ?: return true
            journal.clearMessages(cutoff.toLong())
            store.transaction {
                if (meta("history.pendingJournalClear") == cutoff) setMeta("history.pendingJournalClear", null)
            }
            true
        } catch (_: Exception) { false }
    }

    @Synchronized fun load(restore: (Snapshot) -> Unit): Writer {
        drainDiagnostics()
        var epoch = 0L
        val saved = store.transaction {
            epoch = voiceEpoch()
            val entries = messages().map { message ->
                val local = meta("history.local." + message.id.value)?.let(::JSONObject)
                    ?.takeIf { it.optString("visible") == message.content }
                val names = message.attachments.map { it.filename }
                val authored = names.takeIf { it.isNotEmpty() }?.let {
                    val words = ChatUpload.authoredText(message.content, it)
                    // Older mixed uploads displayed labels only for Markdown.
                    if (words != message.content) words else ChatUpload.authoredText(message.content,
                        message.attachments.filter { ref -> ref.mediaType == ChatUpload.MARKDOWN }.map { ref -> ref.filename })
                }
                val modelContent = local?.opt("modelContent") as? String
                val summary = meta("history.speech." + message.id.value)
                val cards = runCatching {
                    meta("history.cards." + message.id.value)?.let { CardLinks.linksFromJson(JSONArray(it)) }
                }.getOrNull().orEmpty()
                val undos = runCatching {
                    meta("history.undos." + message.id.value)?.let { CardLinks.undosFromJson(JSONArray(it)) }
                }.getOrNull().orEmpty()
                Entry(message.id.value, message.role, modelContent ?: message.content, message.at,
                    shown = message.content.takeIf { modelContent != null },
                    authoredText = authored,
                    speech = summary,
                    spoken = meta("history.spoken." + message.id.value) ?: summary,
                    attachments = message.attachments.map { OriginAttachment(it.id.value,it.filename,it.mediaType,it.content.value) },
                    merged = meta("history.merged." + message.id.value) == "1",
                    cards = cards,
                    undos = undos,
                    pointerContext = message.pointerContext,
                    failed = meta("history.failed." + message.id.value) == "1")
            }.toMutableList()
            val results = JSONObject(meta("history.results") ?: "{}")
            for (key in results.keys()) {
                val row = results.getJSONObject(key)
                entries += Entry(row.getString("id"), row.getString("role"), row.getString("content"), row.getLong("at"),
                    speech = row.opt("speech") as? String,
                    spoken = (row.opt("spoken") as? String) ?: (row.opt("speech") as? String),
                    cards = CardLinks.linksFromJson(row.optJSONArray("cards")),
                    undos = CardLinks.undosFromJson(row.optJSONArray("undos")))
            }
            val order = JSONObject(meta("history.tieOrder") ?: "{}")
            val header = JSONObject(meta("history.header") ?: "{}")
            Snapshot(entries.sortedWith(compareBy({ it.at }, { order.optInt(it.id, Int.MAX_VALUE) }, { it.id })),
                header.optLong("clearedAt"), WorkspaceDeliveryNaming.receipts(header))
        }
        restore(saved)
        var previous = saved.entries.associate { it.id to it.persisted() }
        return object : Writer {
            private fun PersonalTransaction.writeSnapshot(snapshot: Snapshot, clear: Boolean, byId: Map<String, Entry>) {
                val delivery = snapshot.delivery
                val deliveryRow = delivery?.let { identity ->
                    check(!clear && identity.originAt > snapshot.clearedAt)
                    val committedHeader = JSONObject(meta("history.header") ?: "{}")
                    check(snapshot.clearedAt == committedHeader.optLong("clearedAt") &&
                        identity.originAt > committedHeader.optLong("clearedAt")) { "Conversation was cleared during delivery" }
                    check(identity.expectedLibraryId == null || identity.expectedLibraryId == libraryId.value) { "Delivery library changed" }
                    val lineId = listOf(identity.lineId, WorkspaceDeliveryNaming.legacyResultLineId(identity.deliveryId))
                        .firstOrNull { it in snapshot.workspaceDeliveryReceipts }
                    requireNotNull(lineId) { "Delivery receipt is missing" }
                    requireNotNull(byId[lineId]).also {
                        check(it.role == "assistant" && it.content.isNotBlank())
                    }
                }
                val priorReceipt = delivery?.let { meta(it.receiptKey)?.let(::JSONObject) }
                val results = JSONObject(meta("history.results") ?: "{}")
                val hadResult = delivery?.let { results.has(it.lineId) ||
                    results.has(WorkspaceDeliveryNaming.legacyResultLineId(it.deliveryId)) } ?: false
                if (priorReceipt != null) check(delivery!!.matches(priorReceipt, libraryId.value) &&
                    priorReceipt.opt("displayed") == deliveryRow!!.content) { "Conflicting delivery identity or text" }
                if (clear) {
                    check(snapshot.entries.isEmpty() && snapshot.workspaceDeliveryReceipts.isEmpty())
                    for (id in previous.keys) {
                        if (!WorkspaceDeliveryNaming.isResultLine(id)) deleteMessage(MessageId(id))
                        setMeta("history.local." + id, null)
                        setMeta("history.speech." + id, null)
                        setMeta("history.spoken." + id, null)
                        setMeta("history.merged." + id, null)
                        setMeta("history.failed." + id, null)
                        setMeta("history.cards." + id, null)
                        setMeta("history.undos." + id, null)
                    }
                    setMeta("history.results", null)
                    setMeta("history.pendingJournalClear", snapshot.clearedAt.toString())
                } else for (row in snapshot.entries) {
                    val old = previous[row.id]
                    if (old != byId[row.id]) writeEntry(row, old)
                }
                setMeta("history.tieOrder", tieOrder(snapshot.entries).toString())
                setMeta("history.header", JSONObject().put("clearedAt", snapshot.clearedAt)
                    .put(WorkspaceDeliveryNaming.RECEIPTS_KEY, JSONArray(snapshot.workspaceDeliveryReceipts.sorted())).toString())
                // Legacy rows without an identity remain readable, but cannot manufacture a new receipt.
                if (delivery != null && (priorReceipt != null || !hadResult))
                    setMeta(delivery.receiptKey, delivery.value(libraryId.value).put("displayed", deliveryRow!!.content).toString())
            }

            @Synchronized override fun save(snapshot: Snapshot, clear: Boolean, diagnosticEvents: List<JSONObject>): SaveResult = try {
                val byId = snapshot.entries.associate { it.id to it.persisted() }
                val committedEpoch = store.transaction {
                    val next = if (clear) Math.addExact(voiceEpoch(), 1) else epoch
                    if (clear) setMeta("history.voice.epoch", next.toString())
                    writeSnapshot(snapshot,clear,byId)
                    queueDiagnostics(diagnosticEvents)
                    if (clear) setMeta("diagnostics.conversation.v2", java.util.UUID.randomUUID().toString())
                    next
                }
                previous = byId
                epoch = committedEpoch
                drainDiagnostics()
                SaveResult.SAVED
            } catch (_: Exception) { SaveResult.FAILED }

            @Synchronized override fun saveVoice(snapshot: Snapshot, submission: VoiceSubmission, diagnosticEvents: List<JSONObject>): VoiceSaveResult = try {
                val byId = snapshot.entries.associate { it.id to it.persisted() }
                check(snapshot.entries.lastOrNull()?.let { it.id == submission.messageId && it.role == "user" } == true)
                val result = store.transaction {
                    lookupVoiceReceipt(submission)?.let { return@transaction it }
                    if (voiceEpoch() != epoch) {
                        setMeta(submission.receiptKey, "$epoch\n${submission.signature}")
                        return@transaction VoiceSaveResult.CLEARED
                    }
                    if (message(MessageId(submission.messageId)) != null) return@transaction VoiceSaveResult.CONFLICT
                    writeSnapshot(snapshot,false,byId)
                    setMeta(submission.receiptKey, "$epoch\n${submission.signature}")
                    queueDiagnostics(diagnosticEvents)
                    VoiceSaveResult.SAVED
                }
                if (result == VoiceSaveResult.SAVED) previous = byId
                if (result == VoiceSaveResult.SAVED) drainDiagnostics()
                result
            } catch (_: Exception) { VoiceSaveResult.FAILED }
        }
    }
}
