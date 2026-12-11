package com.mindtravel.reduction.platform.wsl



import com.mindtravel.reduction.runtime.platform.DesktopPlatform
import com.mindtravel.reduction.runtime.platform.LinuxCompanyPlatform
import com.mindtravel.reduction.runtime.platform.LinuxDesktopExecution
import com.mindtravel.reduction.runtime.platform.WorkspaceSupervisorFactory
import java.io.File
import java.util.ServiceLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WslPlatformDiscoveryTest {
    @Test fun loadsOnlyWslProviders() {
        val platform = ServiceLoader.load(DesktopPlatform::class.java).single()
        assertEquals(WslDesktopPlatform::class.java, platform.javaClass)
        assertFalse(platform.execution.nativeWorkspacePaths)
        if (File("/proc/self").isDirectory) {
            val command = listOf("/usr/bin/true")
            assertEquals(command, (platform as WslDesktopPlatform).execution.linuxCommand(command, false))
        }
        val supervisor = ServiceLoader.load(WorkspaceSupervisorFactory::class.java).single()
        assertEquals(LinuxWorkspaceCommandSupervisorFactory::class.java, supervisor.javaClass)
        val company = platform.company(supervisor)
        assertTrue(platform.execution is LinuxDesktopExecution)
        assertTrue(company is LinuxCompanyPlatform)
    }
}
