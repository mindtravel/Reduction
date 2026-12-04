package com.mindtravel.reduction.app.desktophost.host.activity

import org.json.JSONObject

/** Which stored row the activity panel asks to open. */
sealed interface ActivityTarget {
    data class Task(val number: Int) : ActivityTarget { init { require(number > 0) } }
    data class Attempt(val number: Int) : ActivityTarget { init { require(number > 0) } }
    data class Node(val planId: String, val nodeId: String) : ActivityTarget {
        init { require(planId.isNotBlank() && nodeId.isNotBlank()) }
    }

    fun toJson(): JSONObject = when (this) {
        is Task -> JSONObject().put("kind", "task").put("number", number)
        is Attempt -> JSONObject().put("kind", "attempt").put("number", number)
        is Node -> JSONObject().put("kind", "node").put("planId", planId).put("nodeId", nodeId)
    }

    companion object {
        fun decode(raw: String): ActivityTarget {
            val target = JSONObject(raw)
            val keys = target.keys().asSequence().toSet()
            return when (val kind = target.get("kind")) {
                "task", "attempt" -> {
                    require(keys == setOf("kind", "number"))
                    val number = target.get("number")
                    require(number is Int && number > 0)
                    if (kind == "task") Task(number) else Attempt(number)
                }
                "node" -> {
                    require(keys == setOf("kind", "planId", "nodeId"))
                    val plan = target.get("planId")
                    val node = target.get("nodeId")
                    require(plan is String && node is String)
                    Node(plan, node)
                }
                else -> throw IllegalArgumentException("Unknown activity detail kind")
            }
        }
    }
}
