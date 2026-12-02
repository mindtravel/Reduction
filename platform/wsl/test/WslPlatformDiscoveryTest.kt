package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.platform.wsl.LinuxWorkspaceCommandSupervisorFactory
import com.mindtravel.reduction.platform.wsl.WslDesktopPlatform
import com.mindtravel.reduction.runtime.platform.DesktopPlatform

import com.mindtravel.reduction.runtime.platform.WorkspaceSupervisorFactory
import java.io.File
import java.util.ServiceLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class WslPlatformDiscoveryTest {
    @Test fun loadsOnlyWslProviders() {
        val platform = ServiceLoader.load(DesktopPlatform::class.java).single()
        assertEquals(WslDesktopPlatform::class.java, platform.javaClass)
        assertFalse(platform.execution.nativeWorkspacePaths)
        if (File("/proc/self").isDirectory) {
            val command = listOf("/usr/bin/true")
            assertEquals(command, platform.execution.linuxCommand(command, false))
        }
        val supervisor = ServiceLoader.load(WorkspaceSupervisorFactory::class.java).single()
        assertEquals(LinuxWorkspaceCommandSupervisorFactory::class.java, supervisor.javaClass)
    }
}
