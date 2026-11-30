package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.tool.ToolProblem
import com.mindtravel.reduction.feature.chat.data.CardRepository
import com.mindtravel.reduction.feature.chat.data.CardDocument
import com.mindtravel.reduction.core.tool.ToolExecution
import com.mindtravel.reduction.personal.CardId
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** The identity and revision observed before an operation starts reading or transforming its source. */
internal data class CardWriteTarget(
    val scope: String, val cardId: String?, val path: String, val revision: String?, val source: String?,
    val operationId: String = UUID.randomUUID().toString()
) {
    val reference: String get() = cardId ?: path
    val content: String? get() = source?.let(CardDocument::from)

    fun request(document: String, operation: String = operationId): String = JSONObject()
        .put("scope", scope).put("operationId", operation).put("content", document).apply {
            if (cardId == null) put("action", "create").put("path", path).put("rejectExistingPath", true)
            else put("action", "save").put("cardId", cardId).put("revision", requireNotNull(revision))
        }.toString()

    companion object {
        fun read(cards: CardRepository, reference: String, allowCreate: Boolean = false): CardWriteTarget = cards.cardTransaction {
            require(!cards.isProgramCard(reference)) { "程序生成的卡片只读" }
            val row = cards.resolve(reference)
            if (row == null) {
                require(allowCreate && !hasCardId(CardId(reference))) { "卡片不存在" }
                CardWriteTarget(cards.cardWriteScope(), null, requireNotNull(CardRepository.cleanName(reference)), null, null)
            } else {
                val snapshot = JSONObject(cards.cardEditorSnapshot(row.id.value))
                CardWriteTarget(snapshot.getString("scope"), row.id.value, snapshot.getString("path"),
                    snapshot.getString("revision"), row.document)
            }
        }
    }
}

/** Supplied by the host for this invocation only. */
internal class CardCommit(private val source: File?, val creationId: CardId?, private val checkTarget: () -> Unit, private val authorize: (String) -> Unit) {
    fun check(reference: String) = authorize(reference)

    fun beforeWrite() = checkTarget()

    fun requireSource(file: File) {
        if (source != file.toPath().toRealPath().toFile()) throw ToolProblem("permission","导入文件的工作区绑定已变化")
    }
}

internal inline fun <T> CardCommit?.edit(cards: CardRepository, reference: String, crossinline work: () -> T): T {
    if (this == null) return work()
    return cards.batch {
        beforeWrite()
        check(reference)
        val result = work()
        check(reference)
        result
    }
}

internal fun CardCommit?.save(cards: CardRepository, target: CardWriteTarget, document: String): String =
    edit(cards,target.reference) {
        val newId = this?.creationId
        if (target.cardId == null && newId != null) {
            if (cards.cardWriteScope() != target.scope) return@edit "scope_changed"
            if (cards.resolve(target.path) != null) return@edit "path_conflict"
            cards.create(target.path,document,id=newId)
            "saved"
        } else {
            val result = JSONObject(cards.submitCardWrite(target.request(document))).getString("status")
            if (result == "created") "saved" else result
        }
    }

internal class WorkspaceCardTarget(val reference: String, val id: String?, val path: String, val aliases: Set<String>,
                                       val source: File?, val requireCurrent: (String) -> Unit,
                                       val runBound: (String?, () -> ToolExecution) -> ToolExecution)
