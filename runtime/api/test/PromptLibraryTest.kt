package com.mindtravel.reduction.runtime.api

import com.mindtravel.reduction.runtime.api.prompt.PromptLibrary
import com.mindtravel.reduction.runtime.api.prompt.PromptVersion
import org.junit.Assert.assertEquals
import org.junit.Test

class PromptLibraryTest {
    @Test fun mergingAnEarlierSyncedVersionReusesItsSavedIdentity() {
        val incoming = PromptVersion("v1", "model", "旧/新")
        val saved = incoming.copy(id = "sync-b29cfe35993342846fa65e1c4779f93bbf01928b7ee9f27cec6a49bec66a8169")
        val original = incoming.copy(text = "original")
        val local = PromptLibrary(listOf(original, saved), original.id)
        val merged = local.mergeVersions(PromptLibrary(listOf(incoming), incoming.id), useOtherSelection = true)
        assertEquals(local.versions, merged.versions)
        assertEquals(saved, merged.forAssistant())
    }
}
