package com.mindtravel.reduction.platform.android.feature.update.ui

import com.mindtravel.reduction.platform.android.update.ui.ReadyUpdate
import com.mindtravel.reduction.platform.android.update.ui.UpdateStateStore
import com.mindtravel.reduction.platform.android.update.UpdateInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UpdateStateStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun reopensTheVerifiedFileAndRejectsChangedBytes() {
        val directory = temp.newFolder("updates")
        val store = UpdateStateStore(directory)
        val placeholder = ReadyUpdate(158, "1.0.143", "0".repeat(64))
        val apk = store.apk(placeholder)
        apk.parentFile!!.mkdirs()
        apk.writeText("fixture APK")
        val update = placeholder.copy(sha256 = UpdateInstaller.sha256(apk))
        store.write(update)

        val reopened = UpdateStateStore(directory)
        assertEquals(update, reopened.read())
        assertTrue(update.matches(reopened.apk(update)))
        apk.writeText("changed APK")
        assertFalse(update.matches(reopened.apk(update)))

        reopened.clear()
        assertNull(UpdateStateStore(directory).read())
    }

    @Test fun skipsCorruptReceiptsAndOnlyPrunesVersionFolders() {
        val directory = temp.newFolder("updates")
        val store = UpdateStateStore(directory)
        File(directory, "ready.properties").writeText("code=158\nversion=../other\nsha256=" + "0".repeat(64))
        assertNull(store.read())

        val old = File(directory, "v157").apply { mkdir() }
        val selected = File(directory, "v158").apply { mkdir() }
        val unrelated = File(directory, "other").apply { mkdir() }
        store.keepOnly(158)
        assertFalse(old.exists())
        assertTrue(selected.isDirectory)
        assertTrue(unrelated.isDirectory)
    }
}
