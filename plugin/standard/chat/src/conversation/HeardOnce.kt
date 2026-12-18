package com.mindtravel.reduction.plugin.standard.chat.conversation

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Which synced replies this device has already read aloud. It stays on this device: the other
 * device never learns of it. A reply older than the record itself was never meant to be read,
 * so the first start after an upgrade does not read the backlog.
 */
class HeardOnce(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {
    private var since = 0L
    private val heard = LinkedHashSet<String>()

    init {
        val saved = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
        if (saved == null) {
            since = clock()
            save()
        } else {
            since = saved.getLong("since")
            val ids = saved.getJSONArray("ids")
            for (index in 0 until ids.length()) heard += ids.getString(index)
        }
    }

    /** The replies among [arrived] not read yet, now recorded as read. Ids and times only. */
    @Synchronized
    fun take(arrived: List<Pair<String, Long>>): List<String> {
        val fresh = arrived.filter { (id, at) -> at >= since && id !in heard }.map { it.first }
        if (fresh.isEmpty()) return fresh
        heard += fresh
        while (heard.size > KEPT) heard.remove(heard.first())
        save()
        return fresh
    }

    private fun save() {
        file.parentFile?.mkdirs()
        val temporary = File(file.path + ".tmp")
        temporary.writeText(JSONObject().put("since", since).put("ids", JSONArray(heard.toList())).toString(), Charsets.UTF_8)
        if (!temporary.renameTo(file)) { file.delete(); check(temporary.renameTo(file)) { "已念记录无法保存" } }
    }

    private companion object { const val KEPT = 500 }
}
