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
        assertEquals("classic",LibraryAppearance(store).export().getJSONObject("skin").getString("value"))
    }

    /** Versions before the skin rename reject an underscore, and they share this library through sync and reinstall. */
    @Test fun renamedSkinsAreStoredUnderTheIdentifiersOlderVersionsAccept() {
        val olderVersions = Regex("[a-z][a-z0-9-]{0,39}")
        for ((chosen, stored) in listOf("handwritten_letter" to "letter-paper", "black_minimal" to "classic",
            "white_minimal" to "minimal", "custom-jade" to "custom-jade")) {
            val store = testLibrary(temp.newFolder())
            assertTrue(LibraryAppearance(store).set("skin", chosen))
            assertEquals(stored, store.preferences().skin)
            assertTrue(stored, olderVersions.matches(store.preferences().skin!!))
        }
    }
}
