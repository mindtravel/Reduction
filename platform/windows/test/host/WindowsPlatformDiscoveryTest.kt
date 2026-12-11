package com.mindtravel.reduction.platform.windows.host

import com.mindtravel.reduction.platform.windows.WindowsWorkspaceCommandSupervisorFactory
import com.mindtravel.reduction.platform.windows.WindowsDesktopPlatform
import com.mindtravel.reduction.runtime.platform.DesktopPlatform
import com.mindtravel.reduction.runtime.platform.LinuxCompanyPlatform
import com.mindtravel.reduction.runtime.platform.LinuxDesktopExecution
import com.mindtravel.reduction.runtime.platform.WorkspaceSupervisorFactory
import java.util.ServiceLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowsPlatformDiscoveryTest {
    @Test fun loadsOnlyWindowsProviders() {
        val platform = ServiceLoader.load(DesktopPlatform::class.java).single()
        assertEquals(WindowsDesktopPlatform::class.java, platform.javaClass)
        assertTrue(platform.execution.nativeWorkspacePaths)
        assertFalse(platform.execution is LinuxDesktopExecution)
        val supervisor = ServiceLoader.load(WorkspaceSupervisorFactory::class.java).single()
        assertEquals(WindowsWorkspaceCommandSupervisorFactory::class.java, supervisor.javaClass)
        assertFalse(platform.company(supervisor) is LinuxCompanyPlatform)
    }
}
