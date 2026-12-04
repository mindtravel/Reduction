package com.mindtravel.reduction.runtime.loading.tool

import org.json.JSONObject
import com.mindtravel.reduction.runtime.api.CanonicalJson
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import java.io.InputStream

class CardSnapshot(val title: String, val document: String, val cardId: String,
    val purpose: String, val attachments: List<AttachmentRef>, val openOriginal: (AttachmentId) -> InputStream) {
    val hash = CanonicalJson.digest(document.toByteArray(Charsets.UTF_8))
    val receipt = JSONObject().put("id",cardId).put("title",title).put("sha256",hash)

    fun toCard() = Card(CardId(cardId), title.substringAfterLast('/'),
        title.substringBeforeLast('/', ""), document, purpose = purpose, attachments = attachments)
}

fun WorkspaceCardLibrary.deliverySnapshot(key: String): CardSnapshot {
    val row = requireNotNull(resolve(key)) { "卡片不存在" }
    return CardSnapshot(listOf(row.folder, row.title).filter(String::isNotEmpty).joinToString("/"),row.document,row.id.value,row.purpose,row.attachments,::openOriginal)
}

