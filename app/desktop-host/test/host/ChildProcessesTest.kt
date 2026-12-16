package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.process.ChildProcesses
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChildProcessesTest {
    private fun spawnSleep(seconds: Int = 60): Process {
        val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val command = if (windows) listOf("cmd", "/c", "ping", "-n", (seconds + 1).toString(), "127.0.0.1")
        else listOf("sh", "-c", "sleep $seconds")
        return ProcessBuilder(command).redirectErrorStream(true).start()
    }

    @Test fun registeredChildIsEndedByTheBackendExitRegistry() {
        val child = ChildProcesses.register(spawnSleep())
        try {
            assertTrue("fixture child must be alive before exit", child.isAlive)
            assertTrue(ChildProcesses.alivePids().contains(child.pid()))
            val remaining = ChildProcesses.terminateAll(3_000)
            assertFalse("backend must end every child it recorded", child.isAlive)
            assertTrue("no recorded child may remain: $remaining", remaining.isEmpty())
        } finally {
            if (child.isAlive) child.destroyForcibly()
        }
    }

    @Test fun registryOnlyEndsProcessesItStartedAndStillOwns() {
        val unregistered = spawnSleep()
        try {
            // Negative control: a process this backend did not start is never discovered or killed.
            ChildProcesses.terminateAll(200)
            assertTrue("unregistered process must survive", unregistered.isAlive)
            assertFalse(ChildProcesses.alivePids().contains(unregistered.pid()))
        } finally {
            if (unregistered.isAlive) unregistered.destroyForcibly()
            unregistered.waitFor()
        }
    }

    /** Test doubles and wrapped processes have no handle; registering one must not break the caller. */
    @Test fun aProcessWithoutAHandleIsReturnedUntouched() {
        val handleless = object : Process() {
            override fun getOutputStream() = java.io.OutputStream.nullOutputStream()
            override fun getInputStream() = java.io.InputStream.nullInputStream()
            override fun getErrorStream() = java.io.InputStream.nullInputStream()
            override fun waitFor() = 0
            override fun exitValue() = 0
            override fun destroy() = Unit
        }
        val before = ChildProcesses.alivePids()
        org.junit.Assert.assertSame(handleless, ChildProcesses.register(handleless))
        ChildProcesses.unregister(handleless)
        org.junit.Assert.assertEquals(before, ChildProcesses.alivePids())
    }
}
