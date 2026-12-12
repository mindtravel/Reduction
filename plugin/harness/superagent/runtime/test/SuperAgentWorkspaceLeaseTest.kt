package com.mindtravel.reduction.plugin.harness.superagent.runtime

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceStateLease
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SuperAgentWorkspaceLeaseTest {
    @get:Rule val temporary=TemporaryFolder()
    @Test fun theSameCanonicalStateDirectoryCannotBeOpenedTwice() {
        val root=File(temporary.root,"workspace")
        WorkspaceStateLease.acquire(root).use { first->
            first.requireHeld()
            assertThrows(IllegalStateException::class.java) { WorkspaceStateLease.acquire(File(root,"../workspace")) }
            assertEquals(listOf("superagent.lock"),root.listFiles()!!.map { it.name })
            first.requireHeld()
        }
        WorkspaceStateLease.acquire(root).use { it.requireHeld() }
    }
    @Test fun independentWorkspacesCanRunTogetherAndClosingDoesNotReleaseAnotherLock() {
        val one=WorkspaceStateLease.acquire(File(temporary.root,"one"))
        val two=WorkspaceStateLease.acquire(File(temporary.root,"two"))
        try {
            one.close();one.close()
            assertThrows(IllegalStateException::class.java) { one.requireHeld() }
            two.requireHeld()
            WorkspaceStateLease.acquire(File(temporary.root,"one")).use { it.requireHeld();two.requireHeld() }
            assertThrows(IllegalStateException::class.java) { WorkspaceStateLease.acquire(File(temporary.root,"two")) }
        } finally { one.close();two.close() }
    }
    @Test fun actualProcessExitReleasesItsLockWithoutResettingOrDeletingTheDirectory() {
        val root=File(temporary.root,"child")
        val executable=File(System.getProperty("java.home"),"bin/"+if(System.getProperty("os.name").startsWith("Windows"))"java.exe" else "java")
        val classpath=listOf(LeaseProbe::class.java,WorkspaceStateLease::class.java,Unit::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()).path }.distinct().joinToString(File.pathSeparator)
        val child=ProcessBuilder(executable.path,"-cp",classpath,LeaseProbe::class.java.name,root.path).redirectErrorStream(true).start()
        val reader=Executors.newSingleThreadExecutor()
        try {
            val line=reader.submit<String?> { child.inputStream.bufferedReader().readLine() }.get(8,TimeUnit.SECONDS)
            assertEquals("LOCKED",line);assertTrue(child.isAlive)
            assertThrows(IllegalStateException::class.java) { WorkspaceStateLease.acquire(root) }
            val marker=File(root,"preserved.txt").also { it.writeText("keep") }
            child.destroyForcibly();assertTrue(child.waitFor(5,TimeUnit.SECONDS))
            WorkspaceStateLease.acquire(root).use { it.requireHeld();assertEquals("keep",marker.readText()) }
        } finally {
            if(child.isAlive)child.destroyForcibly()
            assertTrue(child.waitFor(5,TimeUnit.SECONDS))
            reader.shutdownNow();assertTrue(reader.awaitTermination(5,TimeUnit.SECONDS))
        }
    }
}

object LeaseProbe {
    @JvmStatic fun main(arguments:Array<String>) {
        WorkspaceStateLease.acquire(File(arguments.single())).use {
            println("LOCKED");System.out.flush();readlnOrNull()
        }
    }
}
