package com.mindtravel.reduction.app.desktopcommon.host

import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.platform.DesktopPlatform
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.platform.LinuxCompanyPlatform
import com.mindtravel.reduction.runtime.platform.WorkspaceSupervisorFactory

/** Host services supplied by the platform launcher that loaded this desktop. */
object DesktopRuntime {
    private val host = PluginHost.shared()
    val platform: DesktopPlatform by lazy {
        host.services(DesktopPlatform::class.java).singleOrNull()
            ?: error("The desktop launcher must provide one platform adapter")
    }
    val company: CompanyPlatform by lazy {
        val supervisor = host.services(WorkspaceSupervisorFactory::class.java).single()
        platform.company(supervisor)
    }

    /** The Linux/WSL-only entry points, available only when that launcher is loaded. */
    val linuxCompany: LinuxCompanyPlatform by lazy {
        company as? LinuxCompanyPlatform
            ?: error("The loaded desktop launcher has no Linux workspace execution entry points")
    }
}
