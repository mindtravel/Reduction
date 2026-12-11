package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.runtime.api.materials.CardId
import org.json.JSONObject
import java.io.File
import com.mindtravel.reduction.runtime.api.card.CardWriteTarget

val CardWriteTarget.content: String? get() = source?.let(CardDocument::from)

fun CardWriteTarget.Companion.read(cards: CardRepository, reference: String, allowCreate: Boolean = false): CardWriteTarget = cards.cardTransaction {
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

/** Supplied by the host for this invocation only. */
class CardCommit(private val source: File?, val creationId: CardId?, private val checkTarget: () -> Unit, private val authorize: (String) -> Unit) {
    fun check(reference: String) = authorize(reference)

    fun beforeWrite() = checkTarget()

    fun requireSource(file: File) {
        if (source != file.toPath().toRealPath().toFile()) throw ToolProblem("permission","导入文件的工作区绑定已变化")
    }
}

inline fun <T> CardCommit?.edit(cards: CardRepository, reference: String, crossinline work: () -> T): T {
    if (this == null) return work()
    return cards.batch {
        beforeWrite()
        check(reference)
        val result = work()
        check(reference)
        result
    }
}

fun CardCommit?.save(cards: CardRepository, target: CardWriteTarget, document: String): String =
    edit(cards,target.reference) {
        val newId = this?.creationId
        if (target.cardId == null && newId != null) {
            if (cards.cardWriteScope() != target.scope) return@edit "scope_changed"
            if (cards.pathOccupied(target.path, newId)) return@edit "path_conflict"
            cards.createCard(target.path,document,id=newId)
            "saved"
        } else {
            val result = JSONObject(cards.submitCardWrite(target.request(document))).getString("status")
            if (result == "created") "saved" else result
        }
    }
