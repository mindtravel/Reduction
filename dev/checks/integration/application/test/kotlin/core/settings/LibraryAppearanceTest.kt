package com.mindtravel.reduction.checks.application.core.settings

import com.mindtravel.reduction.plugin.standard.settings.LibraryAppearance

import com.mindtravel.reduction.checks.application.testLibrary
import com.mindtravel.reduction.checks.application.blockPersonalWrites
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibraryAppearanceTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun failedSaveCannotChangeTheConfirmedAppearanceOrNotifyObservers() {
        val directory = temp.newFolder()
        val store = testLibrary(directory)
        val appearance = LibraryAppearance(store)
        assertTrue(appearance.set("language","zh"))
        var notifications = 0
        appearance.onChange = { notifications++ }
        blockPersonalWrites(directory,"content_parts").use {
            assertThrows(Exception::class.java) { appearance.set("language","en") }
        }
        assertEquals("zh",store.preferences().language)
        assertEquals(0,notifications)
        assertTrue(appearance.set("language","en"))
        assertEquals("en",store.preferences().language)
        assertEquals(1,notifications)
        assertTrue(appearance.set("language","en"))
        assertEquals(1,notifications)
    }

    @Test fun notificationFailureDoesNotTurnACommittedChangeIntoAFailedSave() {
        val store = testLibrary(temp.newFolder())
        val appearance = LibraryAppearance(store)
        appearance.onChange = { error("observer failed") }
        assertTrue(appearance.set("skin","black_minimal"))
        assertEquals("black_minimal",LibraryAppearance(store).export().getJSONObject("skin").getString("value"))
    }
}
