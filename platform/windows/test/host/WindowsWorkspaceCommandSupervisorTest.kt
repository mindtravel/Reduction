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

    @Test fun missingPythonAndSupervisorAreNamedInTheFailure() {
        val missingPython = assertThrows(IllegalArgumentException::class.java) {
            WindowsWorkspaceCommandSupervisor.start(emptyMap())
        }
        assertTrue(missingPython.message.orEmpty().contains("REDUCTION_WORKSPACE_PYTHON"))

        val python = temporary.newFile("python.exe")
        val missingSupervisor = assertThrows(IllegalArgumentException::class.java) {
            WindowsWorkspaceCommandSupervisor.start(mapOf("REDUCTION_WORKSPACE_PYTHON" to python.absolutePath))
        }
        assertTrue(missingSupervisor.message.orEmpty().contains("REDUCTION_WORKSPACE_SUPERVISOR"))
    }

    @Test fun aSupervisorWithoutItsNativeHelperIsRejectedBeforeAnyProcessStarts() {
        val python = temporary.newFile("python.exe")
        val supervisor = temporary.newFile("workspace_command.py")
        val failure = assertThrows(IllegalArgumentException::class.java) {
            WindowsWorkspaceCommandSupervisor.start(mapOf(
                "REDUCTION_WORKSPACE_PYTHON" to python.absolutePath,
                "REDUCTION_WORKSPACE_SUPERVISOR" to supervisor.absolutePath,
            ))
        }
        assertTrue(failure.message.orEmpty().contains("ReductionWorkspace.exe"))
    }

    @Test fun aRelativeComponentPathIsRejectedWithItsName() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            WindowsWorkspaceCommandSupervisor.start(mapOf("REDUCTION_WORKSPACE_PYTHON" to "python.exe"))
        }
        assertTrue(failure.message.orEmpty().contains("REDUCTION_WORKSPACE_PYTHON"))
    }
}
