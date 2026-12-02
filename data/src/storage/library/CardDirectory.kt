package com.mindtravel.reduction.data.storage.library

import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import org.json.JSONArray

data class CardDirectoryEntry(val id: CardId, val path: String, val purpose: String, val chars: Int, val updatedAt: Long)

// Schema 3 stores [document, purpose] across bounded pages. For a complete, ordinary JSON
// row SQLite can return just its length and purpose. Its length() counts Unicode code points
// and stops at NUL, so supplementary characters and Unicode escapes use the original decoder.
private val projectedPage = """
    CASE WHEN p.part=0 AND json_valid(p.body)
        AND NOT EXISTS(SELECT 1 FROM content_parts other WHERE other.kind=p.kind AND other.id=p.id AND other.part<>0)
        AND instr(p.body,'\u')=0
    THEN CASE WHEN json_array_length(p.body)=2 AND json_type(p.body,'$[0]')='text' AND json_type(p.body,'$[1]')='text'
        AND (length(CAST(json_extract(p.body,'$[0]') AS BLOB))=length(json_extract(p.body,'$[0]'))
            OR json_extract(p.body,'$[0]') NOT GLOB ('*[' || char(65536) || '-' || char(1114111) || ']*'))
        THEN 'M' || json_array(length(json_extract(p.body,'$[0]')),json_extract(p.body,'$[1]'))
        ELSE 'P' || p.body END
    ELSE 'P' || p.body END
""".trimIndent()

internal fun LedgerSql.readCardDirectory(hasSqlJson: Boolean): List<CardDirectoryEntry> {
    val names = mutableMapOf<String, Card>()
    scan("""
        SELECT r.id,r.deleted,coalesce(n.title,''),coalesce(n.folder,''),coalesce(n.updated,'')
        FROM records r LEFT JOIN card_names n ON n.id=r.id
        WHERE r.kind='card'
    """.trimIndent()) { row ->
        val id = CardId(row[0])
        if (row[1] != "1") names[id.value] = Card(id, row[2], row[3], updatedAt = row[4].toLong())
    }
    if (names.isEmpty()) return emptyList()

    val entries = ArrayList<CardDirectoryEntry>(names.size)
    val content = StringBuilder()
    var current: Card? = null
    var projected = false
    fun finishCard() {
        val card = current ?: return
        val fields = JSONArray(content.toString())
        val chars = if (projected) fields.getInt(0) else fields.getString(0).length
        entries += CardDirectoryEntry(card.id, card.fullPath(), fields.getString(1), chars, card.updatedAt)
        content.setLength(0)
    }
    val page = if (hasSqlJson) projectedPage else "'P' || p.body"
    scan("""
        SELECT p.id,$page FROM content_parts p
        JOIN records r ON r.kind=p.kind AND r.id=p.id
        WHERE p.kind='card' AND r.deleted=0 ORDER BY p.id,p.part
    """.trimIndent()) { (id, value) ->
        if (current?.id?.value != id) {
            finishCard()
            current = names.getValue(id)
            projected = value.startsWith('M')
        }
        content.append(value, 1, value.length)
    }
    finishCard()
    check(entries.size == names.size) { "Missing card content" }
    return entries
}
