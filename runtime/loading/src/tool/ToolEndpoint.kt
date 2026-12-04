package com.mindtravel.reduction.runtime.loading.tool

/** Network-capable CLI tools receive only their own host-selected address and token-file reference. */
data class ToolEndpoint(val address: String, val tokenFile: String)

/** A host contract a device plugin uses to read its endpoint when a tool is invoked, never before. */
fun interface ToolEndpointSource {
    fun read(): ToolEndpoint
}
