package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages

/** Company consumes the host's enabled capabilities through this registration contract. */
interface CompanyToolPlugins {
    val packages: CapabilityPackages
    fun permits(tool: String): Boolean
    fun mcpReadGroups(): Set<String> = emptySet()
    fun registerNativeTools(catalog: CompanyToolCatalog)
    fun registerNativeTools(catalog: CompanyToolCatalog, signal: com.mindtravel.reduction.runtime.api.CancelSignal) =
        registerNativeTools(catalog)
}

interface CompanyToolCatalog {
    val interactive: Boolean get() = false
    fun registerHostedTool(tool: ChatTool, origin: String, repeatable: Boolean, enabled: () -> Boolean)
}
