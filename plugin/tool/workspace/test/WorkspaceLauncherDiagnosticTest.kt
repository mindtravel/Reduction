package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.platform.PlatformProcesses

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandMount

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess

import com.mindtravel.reduction.runtime.api.CancelSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WorkspaceLauncherDiagnosticTest {
    @Test fun reportsChildFailureAfterMixedWindowsAndLinuxOutput() {
        val windowsNotice = "wsl: 检测到 localhost 代理配置\r\n".toByteArray(Charsets.UTF_16LE)
        val childError = "Workspace command supervisor: [Errno 2] No such file or directory: '工单'\n"
        assertEquals(childError.trim(), workspaceLauncherDiagnostic(windowsNotice + childError.toByteArray()))
    }

    @Test fun handlesWindowsOnlyErrorAndDirectLinuxDiagnostic() {
        val windowsError = "wsl: 无法启动发行版"
        val withBom = byteArrayOf(0xff.toByte(), 0xfe.toByte()) + windowsError.toByteArray(Charsets.UTF_16LE)
        assertEquals(windowsError, workspaceLauncherDiagnostic(withBom))
        val direct = "systemd-run: Failed to connect to bus: 权限不足"
        assertEquals(direct, workspaceLauncherDiagnostic(direct.toByteArray()))
    }

    @Test fun launchFailureReportsTheActualChildExitAndErrorWithoutCallingWsl() {
        val directory = Files.createTempDirectory("workspace-command-launch").toRealPath().toFile()
        try {
            val platform = object : PlatformProcesses {
                val windows = System.getProperty("os.name").startsWith("Windows")
                override fun localPath(path: String) = File(path)
                override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean) =
                    error("The supplied process supervisor must be used")
            }
            val java = File(System.getProperty("java.home"), if (platform.windows) "bin/java.exe" else "bin/java")
            val classpath = listOf(ExitBeforeReceipt::class.java, Unit::class.java)
                .joinToString(File.pathSeparator) { File(it.protectionDomain.codeSource.location.toURI()).path }
            val supervisor = WorkspaceCommandSupervisor {
                ProcessBuilder(java.path, "-cp", classpath, ExitBeforeReceipt::class.java.name).start()
            }
            val runner = WorkspaceProcessRunner(platform, { error("A failed launch has no process-tree receipt") }, supervisor)
            val failure = assertThrows(IllegalStateException::class.java) {
                runner.execute("verify", directory.path, listOf("git"), emptyMap(), CancelSignal(), 5000,
                    WorkspaceCommandAccess(listOf(WorkspaceCommandMount(directory, true)), emptyList(), checkCurrent = {}))
            }
            assertEquals("Isolated workspace command unavailable (launcher exit 125): $childFailure", failure.message)
        } finally {
            Files.delete(directory.toPath())
        }
    }

    object ExitBeforeReceipt {
        @JvmStatic fun main(args: Array<String>) {
            System.err.write("wsl: 检测到 localhost 代理配置\r\n".toByteArray(Charsets.UTF_16LE))
            System.err.write(childFailure.toByteArray(Charsets.UTF_8))
            System.err.flush()
            kotlin.system.exitProcess(125)
        }
    }

    private companion object {
        const val childFailure = "Workspace command supervisor: [Errno 2] Workspace path not found"
    }
}
