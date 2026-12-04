package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages

/** Company consumes the host's enabled capabilities through this registration contract. */
interface CompanyToolPlugins {
    val packages: CapabilityPackages
    fun permits(tool: String): Boolean
    fun registerNativeTools(catalog: CompanyToolCatalog)
}

interface CompanyToolCatalog {
    fun registerHostedTool(tool: ChatTool, origin: String, repeatable: Boolean, enabled: () -> Boolean)
}
