package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages

/** The one capability-plugin double: it permits everything and registers nothing unless overridden. */
open class TestCompanyToolPlugins(
    override val packages: CapabilityPackages,
    private val permit: (String) -> Boolean = { true },
) : CompanyToolPlugins {
    override fun permits(tool: String) = permit(tool)
    override fun registerNativeTools(catalog: CompanyToolCatalog) = Unit
}
