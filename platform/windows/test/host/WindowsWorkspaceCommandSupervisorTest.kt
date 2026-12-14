package com.mindtravel.reduction.platform.windows.host

import com.mindtravel.reduction.platform.windows.WindowsWorkspaceCommandSupervisor
import java.io.File
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WindowsWorkspaceCommandSupervisorTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun theNativeHelperIsRequired() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            WindowsWorkspaceCommandSupervisor.start(emptyMap())
        }
        assertTrue(failure.message.orEmpty().contains("REDUCTION_WORKSPACE_HELPER"))
    }

    @Test fun aHelperWithoutItsPackagedRuntimeIsRejectedBeforeAnyProcessStarts() {
        val helper = temporary.newFile("ReductionWorkspace.exe")
        val noBusybox = assertThrows(IllegalArgumentException::class.java) {
            WindowsWorkspaceCommandSupervisor.start(mapOf("REDUCTION_WORKSPACE_HELPER" to helper.absolutePath))
        }
        assertTrue(noBusybox.message.orEmpty().contains("busybox.exe"))

        temporary.newFile("busybox.exe")
        val noGit = assertThrows(IllegalArgumentException::class.java) {
            WindowsWorkspaceCommandSupervisor.start(mapOf("REDUCTION_WORKSPACE_HELPER" to helper.absolutePath))
        }
        assertTrue(noGit.message.orEmpty().contains("git/manifest.json"))
    }

    @Test fun aRelativeHelperPathIsRejectedWithItsName() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            WindowsWorkspaceCommandSupervisor.start(mapOf("REDUCTION_WORKSPACE_HELPER" to "ReductionWorkspace.exe"))
        }
        assertTrue(failure.message.orEmpty().contains("REDUCTION_WORKSPACE_HELPER"))
    }
}
