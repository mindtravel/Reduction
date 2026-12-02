package com.mindtravel.reduction.plugin.harness.legacy.host.workspace


import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import org.json.JSONObject
import java.io.File

/** A display facet shared by the intake form and the directory. It confers no permissions. */
class TicketTopics(configDirectory: (() -> File)? = null) {
    val labels: Map<String,String> by lazy {
        fun decode(text:String): Map<String,String> {
            val json=JSONObject(text)
            return json.keys().asSequence().associateWith { id ->
                require(id.matches(Regex("[a-z][a-z0-9_-]{0,31}")) && id!="all") { "无效的类别编号" }
                json.getString(id).trim().also { require(it.length in 1..40) { "类别名称需要 1 至 40 字" } }
            }
        }
        val defaults=requireNotNull(javaClass.getResourceAsStream("/ticket-topics.json"))
            .bufferedReader(Charsets.UTF_8).use { decode(it.readText()) }
        val configured = configDirectory?.invoke()?.resolve("ticket-topics.json")
        defaults + if(configured != null && configured.isFile) decode(configured.readText()) else emptyMap()
    }

    fun requireTopic(id: String): String = id.also { require(it in labels) { "未知工单类别" } }
    companion object {
        fun key(row: JSONObject) = when (row.getString("kind")) {
            "order" -> "order/" + row.getString("id")
            "chief" -> "chief/" + row.getString("id")
            "node" -> "node/" + row.getString("planId") + "/" + row.getString("nodeId")
            else -> "task/" + row.getInt("number")
        }
    }
}
