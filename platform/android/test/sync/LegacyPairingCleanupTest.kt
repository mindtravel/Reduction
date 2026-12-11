package com.mindtravel.reduction.platform.android.sync

import android.content.SharedPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class LegacyPairingCleanupTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun corruptLegacyPairingFilesAreRemovedWithoutBeingParsed() {
        val directory = temporary.newFolder()
        for (name in listOf(LegacyPairingCleanup.CLOUD_PAIRING, LegacyPairingCleanup.ACCOUNT_SESSION)) {
            File(directory, name).writeBytes(ByteArray(64) { 0xff.toByte() })
        }
        val cleared = AtomicBoolean(false)
        val commits = AtomicInteger()
        val editor = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)) { proxy, op, _ ->
            when (op.name) {
                "clear" -> { cleared.set(true); proxy }
                "commit" -> { commits.incrementAndGet(); true }
                else -> proxy
            }
        } as SharedPreferences.Editor
        val preferences = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)) { _, method, _ ->
            when (method.name) {
                "edit" -> editor
                else -> error("Unexpected preference read " + method.name)
            }
        } as SharedPreferences

        LegacyPairingCleanup.purge(directory, preferences)

        assertFalse(File(directory, LegacyPairingCleanup.CLOUD_PAIRING).exists())
        assertFalse(File(directory, LegacyPairingCleanup.ACCOUNT_SESSION).exists())
        assertTrue(cleared.get())
        assertTrue(commits.get() == 1)
    }
}
