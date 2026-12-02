package com.mindtravel.reduction.personal

import com.mindtravel.reduction.runtime.materials.Card
import com.mindtravel.reduction.runtime.materials.CardId

import org.json.JSONArray
import org.json.JSONObject

/** Binds the stable ID, title, folder, document, purpose, timestamp and ordered original references. */
fun Card.lifecycleRevision(): String = PersonalWire.digest(JSONArray().put(id.value).put(PersonalWire.card(this)))

internal fun Card.fullPath(): String = if (folder.isEmpty()) title else "$folder/$title"

class CardLifecycleException(val code: String, message: String) : IllegalStateException(message)

data class TrashedCard(val trashId: String, val card: Card, val deletedAt: Long)
data class TrashedCardInfo(val trashId: String, val cardId: CardId, val path: String, val deletedAt: Long)
