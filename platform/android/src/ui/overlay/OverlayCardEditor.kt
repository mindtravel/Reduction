package com.mindtravel.reduction.platform.android.ui.overlay

import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.CardId
import org.json.JSONObject
import java.util.UUID

/** A native editor journal; all card writes still go through submitCardWrite. */
internal class OverlayCardEditor(
    private val cards: CardRepository,
    private val read: (String) -> String?,
    private val write: (String, String?) -> Boolean,
    private val submit: (String) -> String = cards::submitCardWrite,
    private val observe: (String, String) -> Unit = { _, _ -> }
) {
    data class Draft(
        val cardId: String, val path: String, val scope: String, val revision: String,
        val text: String, val pending: String? = null
    ) {
        val key: String get() = "overlay-edit:$scope:$cardId"

        fun encoded(): String = JSONObject().put("schema", 1).put("cardId", cardId)
            .put("path", path).put("scope", scope).put("revision", revision).put("text", text)
            .apply { pending?.let { put("pending", it) } }.toString()
    }

    data class Result(val status: String)

    var draft: Draft? = null
        private set
    private var submitting = false

    /** Reopening a live session keeps its original scope, even if the library changed. */
    fun open(cardId: String): Draft? {
        draft?.let {
            if (it.cardId == cardId) return it
            check(!submitting) { "保存结果尚未核对，不能切换编辑卡片" }
            check(persist(it)) { "无法保存当前浮窗草稿，请先保留编辑内容" }
        }
        val scope = cards.cardWriteScope()
        val key = "overlay-edit:$scope:$cardId"
        val stored = read(key)
        val opened = if (stored != null) decode(stored, cardId, scope) else {
            val raw = cards.cardEditorSnapshot(cardId)
            if (raw.isEmpty()) return null
            val snapshot = JSONObject(raw)
            require(snapshot.getString("cardId") == cardId && snapshot.getString("scope") == scope)
            Draft(cardId, snapshot.getString("path"), scope, snapshot.getString("revision"), snapshot.getString("content"))
        }
        draft = opened
        // A failed initial draft write is retried by update/save; the in-memory text stays available.
        persist(opened)
        if (stored != null) observe(if (opened.pending == null) "FO11" else "FO08", if (opened.pending == null) "Draft" else "Pending")
        return opened
    }

    /** Keep the newest text in memory even when local storage refuses it. */
    fun update(text: String): Boolean {
        val current = draft ?: return false
        val next = current.copy(text = text)
        draft = next
        val stored = persist(next)
        if (stored && current.pending != null && current.text != text) observe("FO09", "Pending")
        return stored
    }

    fun save(text: String): Result {
        if (submitting) return Result("pending")
        submitting = true
        return try { saveOnce(text) } finally { submitting = false }
    }

    private fun saveOnce(text: String): Result {
        if (draft == null) return Result("unavailable")
        if (!update(text)) {
            observe(if (draft?.pending == null) "FO06" else "FO14", "StorageBlocked")
            return Result("storage_error")
        }
        var current = requireNotNull(draft)
        val scope = try { cards.cardWriteScope() } catch (_: Exception) { return Result("unavailable") }
        if (scope != current.scope) {
            observe(if (current.pending == null) "FO07" else "FO12", "ScopeChanged")
            return Result("scope_changed")
        }
        if (current.pending == null) {
            val request = try { JSONObject().put("scope", current.scope).put("operationId", UUID.randomUUID().toString())
                .put("action", "save").put("cardId", current.cardId).put("revision", current.revision)
                .put("content", CardDocument.from(current.text)).toString() } catch (_: Exception) { return Result("invalid") }
            current = current.copy(pending = request)
            draft = current
            if (!persist(current)) {
                observe("FO06", "StorageBlocked")
                return Result("storage_error")
            }
            observe("FO01", "Waiting")
        } else observe("FO04", "Waiting")
        val request = requireNotNull(current.pending)
        val receipt = try { JSONObject(submit(request)) } catch (_: Exception) { return unconfirmed() }
        val latest = draft
        if (latest == null || latest.key != current.key || latest.pending != request) return unconfirmed()
        val status = receipt.optString("status")
        if (status == "saved") {
            if (!validReceipt(receipt, current)) return unconfirmed()
            // submit can finish after newer input was recorded. Never clear that newer text.
            if (CardDocument.from(latest.text) == JSONObject(request).getString("content")) {
                if (!store(latest.key, null)) return unconfirmed("storage_error")
                draft = null
                observe("FO02", "Saved")
                return Result("saved")
            }
            val next = latest.copy(path = receipt.getString("path"), revision = receipt.getString("revision"), pending = null)
            if (!persist(next)) return unconfirmed("storage_error")
            draft = next
            observe("FO10", "Draft")
            return Result("saved_earlier")
        }
        if (status == "scope_changed") {
            observe("FO13", "ScopeChanged")
            return Result(status)
        }
        if (status in setOf("version_conflict", "path_conflict", "operation_conflict", "not_found", "invalid", "limit")) {
            val next = requireNotNull(draft).copy(pending = null)
            if (!persist(next)) return unconfirmed("storage_error")
            draft = next
            observe("FO05", "Conflict")
            return Result(status)
        }
        return unconfirmed()
    }

    private fun unconfirmed(status: String = "pending"): Result {
        observe("FO03", "Pending")
        return Result(status)
    }

    private fun persist(value: Draft): Boolean = try { store(value.key, value.encoded()) } catch (_: Exception) { false }

    private fun string(value: JSONObject, key: String): String = value.get(key).let {
        require(it is String) { "Invalid overlay draft field: $key" }
        it
    }

    private fun store(key: String, value: String?): Boolean = try { write(key, value) } catch (_: Exception) { false }

    private fun validReceipt(receipt: JSONObject, current: Draft): Boolean = runCatching {
        require(string(receipt, "cardId") == current.cardId)
        BlobHash(string(receipt, "revision"))
        string(receipt, "path")
        val attachments = receipt.getJSONArray("attachmentIds")
        for (index in 0 until attachments.length()) require(attachments.get(index) is String)
    }.isSuccess

    private fun decode(raw: String, cardId: String, scope: String): Draft {
        val value = JSONObject(raw)
        require(value.get("schema") == 1 && string(value, "cardId") == cardId && string(value, "scope") == scope)
        CardId(cardId)
        BlobHash(scope)
        val revision = string(value, "revision")
        BlobHash(revision)
        val pending = if (value.has("pending")) string(value, "pending") else null
        pending?.let {
            val request = JSONObject(it)
            require(request.keys().asSequence().toSet() == setOf("scope", "operationId", "action", "cardId", "revision", "content"))
            require(string(request, "scope") == scope && string(request, "cardId") == cardId &&
                string(request, "revision") == revision && string(request, "action") == "save")
            val id = string(request, "operationId")
            require(UUID.fromString(id).toString() == id)
            require(request.get("content") is String)
        }
        return Draft(cardId, string(value, "path"), scope, revision, string(value, "text"), pending)
    }
}
