package com.mindtravel.reduction.runtime.loading.tool

/** A trusted JVM plugin discovered on the host classpath via ServiceLoader. */
interface ChatToolProvider {
    val id: String
    fun tools(): List<ChatTool>
    fun repeatable(tool: String): Boolean = false
}

/** Network-capable CLI tools receive only their own host-selected address and token-file reference. */
data class ToolEndpoint(val address: String, val tokenFile: String)
interface EndpointToolProvider : ChatToolProvider {
    fun toolsWithEndpoint(readEndpoint: () -> ToolEndpoint): List<ChatTool>
}
