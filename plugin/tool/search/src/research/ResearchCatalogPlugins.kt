package com.mindtravel.reduction.plugin.tool.search.research

import com.mindtravel.reduction.runtime.loading.plugin.Plugin
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind

/**
 * Catalogue ownership for the research tools the workspace binds per ticket. The tools need the
 * ticket, materials and cancellation signal, so this declaration only names the capability; the
 * host registers the real executor through [WorkspaceResearchTools].
 */
class ArxivPlugin : Plugin {
    override val id = "arxiv"
    override val kind = PluginKind.TOOL
    override val tools = listOf("arxiv_pdf")
}

/** Catalogue ownership for the alphaXiv discovery tool; see [ArxivPlugin] for the binding model. */
class AlphaXivPlugin : Plugin {
    override val id = "alphaxiv"
    override val kind = PluginKind.TOOL
    override val tools = listOf("alphaxiv_discover")
}
