package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.platform.DesktopPlatform
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.platform.WorkspaceSupervisorFactory
import java.util.ServiceLoader

/** Host services supplied by the platform launcher that loaded this desktop. */
object DesktopRuntime {
    val platform: DesktopPlatform by lazy {
        ServiceLoader.load(DesktopPlatform::class.java).singleOrNull()
            ?: error("The desktop launcher must provide one platform adapter")
    }
    val company: CompanyPlatform by lazy {
        val supervisor = ServiceLoader.load(WorkspaceSupervisorFactory::class.java).single()
        platform.company(supervisor)
    }
}
