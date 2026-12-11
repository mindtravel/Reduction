package com.mindtravel.reduction.app.desktophost.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DataDirectoryLockTest {
    @get:Rule val folder = TemporaryFolder()

    private fun refused(directory: java.io.File): AlreadyRunning = try {
        DataDirectoryLock.acquire(directory)
        fail("a second holder must be refused")
        error("unreachable")
    } catch (failure: AlreadyRunning) {
        failure
    }

    @Test fun aSecondHolderOfTheSameDirectoryIsRefusedAndTheFirstKeepsWorking() {
        val directory = folder.newFolder("data")
        val first = DataDirectoryLock.acquire(directory)
        try {
            val refusal = refused(directory)
            assertEquals("Reduction 已经在运行（数据目录：${directory.path}）。", refusal.message)
            assertEquals("the launcher reads this stable exit code, not localized text", 2, AlreadyRunning.EXIT_CODE)
            assertTrue("the first holder must keep the directory", first.isValid())
        } finally {
            first.close()
        }
    }

    @Test fun differentDirectoriesRunSideBySide() {
        val first = DataDirectoryLock.acquire(folder.newFolder("first"))
        val second = DataDirectoryLock.acquire(folder.newFolder("second"))
        try {
            assertTrue(first.isValid())
            assertTrue(second.isValid())
        } finally {
            first.close()
            second.close()
        }
    }

    @Test fun afterTheFirstReleasesTheDirectoryCanBeTakenAgain() {
        val directory = folder.newFolder("data")
        DataDirectoryLock.acquire(directory).close()
        val again = DataDirectoryLock.acquire(directory)
        try {
            assertTrue(again.isValid())
        } finally {
            again.close()
        }
    }
}
