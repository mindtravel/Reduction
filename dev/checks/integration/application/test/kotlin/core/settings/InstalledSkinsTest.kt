package com.mindtravel.reduction.core.settings

import com.mindtravel.reduction.settings.storage.InstalledSkins
import com.mindtravel.reduction.settings.storage.LibraryAppearance

import com.mindtravel.reduction.testLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InstalledSkinsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun savedSkinProjectsImmediatelyAndAfterReopeningTheLibrary() {
        val directory = temp.newFolder()
        val store = testLibrary(directory)
        val appearance = LibraryAppearance(store)
        val catalogue = skins()
        val updates = mutableListOf<InstalledSkins.PetAppearance>()
        appearance.onChange = { updates += catalogue.petAppearance(store.preferences().skin) }

        val paper = catalogue.petAppearance(store.preferences().skin)
        assertTrue(paper.paper)
        assertTrue(appearance.set("skin", "custom-jade"))
        val jade = catalogue.petAppearance("custom-jade")
        assertFalse(jade.paper)
        assertEquals(0xff225544.toInt(), jade.surface)
        assertEquals(0xffd9ffe6.toInt(), jade.ink)
        assertEquals(jade, updates.single())
        assertEquals(jade, skins().petAppearance(testLibrary(directory).preferences().skin))

        assertTrue(appearance.set("skin", "letter-paper"))
        assertEquals(listOf(jade, paper), updates)
        assertEquals(paper, skins().petAppearance(testLibrary(directory).preferences().skin))
    }

    @Test fun anUnavailableSkinKeepsItsSelectionAndUsesLocalDefaultArtwork() {
        val store = testLibrary(temp.newFolder())
        val appearance = LibraryAppearance(store)
        assertTrue(appearance.set("skin", "unavailable"))
        val stored = store.preferences().skin
        assertEquals("unavailable", stored)
        assertEquals("letter-paper", skins().resolve(stored))
        assertEquals(skins().petAppearance("letter-paper"), skins().petAppearance(stored))
        assertEquals("skins/study-rivers/mountain-seal.webp", skins().petAppearance("study-rivers").illustration)
    }

    private fun skins(): InstalledSkins = InstalledSkins.read("""
        {
          "fallback": "letter-paper",
          "skins": [
            {"id": "letter-paper", "pet": {"shape": "paper", "surface": "#fcf9f0", "ink": "#342b27", "border": "#998c82"}},
            {"id": "custom-jade", "pet": {"surface": "#225544", "ink": "#d9ffe6", "border": "#769c86"}},
            {"id": "study-rivers", "pet": {"shape": "paper", "surface": "#faf4e4", "ink": "#263b35", "border": "#848f7e",
              "illustration": "skins/study-rivers/mountain-seal.webp"}}
          ]
        }
    """.trimIndent().byteInputStream())
}
