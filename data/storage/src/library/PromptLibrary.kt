package com.mindtravel.reduction.core.settings

import org.json.JSONArray
import org.json.JSONObject

data class PromptVersion(val id: String, val model: String, val text: String)

data class PromptLibrary(
    val versions: List<PromptVersion> = emptyList(),
    val assistantId: String = ""
) {
    fun forAssistant(): PromptVersion? = versions.find { it.id == assistantId }

    fun portableText(): String = JSONArray().put(assistantId).put(JSONArray(versions.map {
        JSONArray(listOf(it.id, it.model, it.text))
    })).toString()

    fun mergeVersions(other: PromptLibrary, useOtherSelection: Boolean): PromptLibrary {
        val entries = versions.associateByTo(linkedMapOf()) { it.id }
        var selection = other.assistantId
        for (version in other.versions) {
            var id = version.id
            while (entries[id]?.let { it.model != version.model || it.text != version.text } == true) {
                val identity = com.mindtravel.reduction.personal.PersonalWire.digest(JSONArray(listOf(id, version.model, version.text)))
                id = "sync-$identity"
            }
            entries.putIfAbsent(id, version.copy(id = id))
            if (other.assistantId == version.id) selection = id
        }
        return copy(versions = entries.values.toList(), assistantId = if (useOtherSelection) selection else assistantId)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("versions", JSONArray(versions.map { JSONObject().put("id", it.id).put("model", it.model).put("text", it.text) }))
        .put("assistantId", assistantId)

    companion object {
        fun fromPortable(raw: String): PromptLibrary {
            val row = JSONArray(raw)
            require(row.length() == 2)
            val entries = row.getJSONArray(1)
            val versions = (0 until entries.length()).map { i ->
                val entry = entries.getJSONArray(i)
                require(entry.length() == 3)
                PromptVersion(entry.get(0) as String, entry.get(1) as String, entry.get(2) as String)
            }
            val selected = row.get(0) as String
            require(versions.all { it.id.isNotBlank() } && versions.distinctBy { it.id }.size == versions.size)
            require(selected.isEmpty() || versions.any { it.id == selected })
            return PromptLibrary(versions, selected)
        }
        fun fromJson(json: JSONObject): PromptLibrary {
            require(json.keys().asSequence().toSet() == setOf("versions", "assistantId"))
            val rows = json.getJSONArray("versions")
            val versions = (0 until rows.length()).map { index ->
                val row = rows.getJSONObject(index)
                require(row.keys().asSequence().toSet() == setOf("id", "model", "text"))
                PromptVersion(row.get("id") as String, row.get("model") as String, row.get("text") as String)
            }
            require(versions.all { it.id.isNotBlank() } && versions.distinctBy { it.id }.size == versions.size)
            val assistantId = json.get("assistantId") as String
            require(assistantId.isEmpty() || versions.any { it.id == assistantId })
            return PromptLibrary(versions, assistantId)
        }

    }
}
