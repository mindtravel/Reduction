package com.mindtravel.reduction.plugin.standard.cards.tools

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class CardSourcesPreviousReleaseTest {
    @Test
    fun handWrittenVersionOneSampleKeepsItsMounts() {
        val sample = File(requireNotNull(javaClass.getResource("/card-sources-v1.json")).toURI())

        val sources = CardSources(sample)

        assertEquals(setOf("资料", "项目"), sources.folderNames().toSet())
        val shortcuts = JSONArray(sources.shortcuts())
        val folders = (0 until shortcuts.length()).map { shortcuts.getJSONObject(it).getString("folder") }.toSet()
        assertEquals(setOf("资料", "项目"), folders)
    }
}
