package com.mindtravel.reduction.core.tool

/** A trusted JVM plugin discovered on the host classpath via ServiceLoader. */
interface ChatToolProvider {
    val id: String
    fun tools(): List<ChatTool>
    fun repeatable(tool: String): Boolean = false
}
