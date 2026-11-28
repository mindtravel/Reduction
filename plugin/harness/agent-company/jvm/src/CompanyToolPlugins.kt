package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.settings.CapabilityPackages
import com.mindtravel.reduction.core.tool.ChatTool

/** Company consumes the host's enabled capabilities through this registration contract. */
interface CompanyToolPlugins {
    val packages: CapabilityPackages
    fun permits(tool: String): Boolean
    fun registerNativeTools(catalog: CompanyToolCatalog)
}

interface CompanyToolCatalog {
    fun registerHostedTool(tool: ChatTool, origin: String, repeatable: Boolean, enabled: () -> Boolean)
}
