package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.host.ToolTask
import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages

/** Company consumes the host's enabled capabilities through this registration contract. */
interface CompanyToolPlugins {
    val packages: CapabilityPackages
    fun permits(tool: String): Boolean
    fun mcpGroups(): Set<String> = emptySet()
    fun toolGroupsIn(exclusiveGroup: String): Set<String> = emptySet()
    fun registerNativeTools(catalog: CompanyToolCatalog)
    fun registerNativeTools(catalog: CompanyToolCatalog, signal: CancelSignal) = registerNativeTools(catalog)
    fun registerNativeTools(catalog: CompanyToolCatalog, signal: CancelSignal, task: ToolTask?) = registerNativeTools(catalog, signal)
    /** Closes connections held by this task and verifies their processes exited. */
    fun closeTask(signal: CancelSignal) {}
}

interface CompanyToolCatalog {
    val interactive: Boolean get() = false
    fun registerHostedTool(tool: ChatTool, origin: String, repeatable: Boolean, enabled: () -> Boolean)
}
