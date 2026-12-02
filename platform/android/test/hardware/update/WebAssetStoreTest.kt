package com.mindtravel.reduction.platform.android.hardware.update

import com.mindtravel.reduction.platform.android.update.WebAssetSnapshot
import com.mindtravel.reduction.platform.android.update.WebAssetStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class WebAssetStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private class Fixture(val root: File) {
        val store = WebAssetStore(root)
        var active: String? = null
        fun directory(): File? = active?.let { File(root, it) }
        fun page(): WebAssetSnapshot = store.snapshot(::directory)
        fun stage(text: String, index: Boolean = true): File = store.newStage().apply {
            if (index) resolve("index.html").writeText("index-" + text)
            resolve("lazy").mkdirs()
            resolve("lazy/reader.js").writeText("reader-" + text)
            resolve("lazy/font.woff2").writeBytes(text.toByteArray())
        }
        fun install(text: String): File {
            val staging = stage(text)
            return try { store.publish(staging) { active = it } }
            finally { store.discardStage(staging) }
        }
    }

    private fun WebAssetSnapshot.read(path: String) = file(path)?.readText()

    @Test fun anExistingPageReadsItsOriginalBytesAfterAnotherInstallIncludingSameVersionRetries() {
        val fixture = Fixture(temp.newFolder("web"))
        val oldDirectory = fixture.install("first-download")
        val mainPage = fixture.page()
        val cardOverlay = fixture.page()
        val cardRenderer = fixture.page()
        assertEquals("index-first-download", mainPage.read("index.html"))

        // The display version is independent of the unique physical installation directory.
        val newDirectory = fixture.install("same-version-redownload")
        assertNotEquals(oldDirectory, newDirectory)
        assertTrue(oldDirectory.isDirectory)
        for (page in listOf(mainPage, cardOverlay, cardRenderer)) {
            // These resources were not requested until after publication.
            assertEquals("reader-first-download", page.read("lazy/reader.js"))
            assertArrayEquals("first-download".toByteArray(), page.file("lazy/font.woff2")!!.readBytes())
        }
        val newPage = fixture.page()
        assertEquals("index-same-version-redownload", newPage.read("index.html"))
        assertEquals("reader-same-version-redownload", newPage.read("lazy/reader.js"))
    }

    @Test fun aPageCreatedWithPackagedFallbackDoesNotSwitchWhenTheFirstPackArrives() {
        val fixture = Fixture(temp.newFolder("fallback"))
        val packagedPage = fixture.page()
        fixture.install("new")
        assertNull(packagedPage.file("index.html"))
        assertNull(packagedPage.file("lazy/reader.js"))
        assertEquals("reader-new", fixture.page().read("lazy/reader.js"))
    }

    @Test fun invalidPreparedResourcesLeaveTheCurrentPageAndPointerIntactAndRetrySucceeds() {
        val fixture = Fixture(temp.newFolder("failed-extraction"))
        val oldDirectory = fixture.install("old")
        val page = fixture.page()
        val broken = fixture.stage("incomplete", index = false)
        try {
            assertThrows(IllegalStateException::class.java) {
                fixture.store.publish(broken) { fixture.active = it }
            }
        } finally { fixture.store.discardStage(broken) }
        assertFalse(broken.exists())
        assertEquals(oldDirectory, fixture.directory())
        assertEquals("reader-old", page.read("lazy/reader.js"))
        fixture.install("retry")
        assertEquals("reader-old", page.read("lazy/reader.js"))
        assertEquals("reader-retry", fixture.page().read("lazy/reader.js"))
    }

    @Test fun anActivationFailureKeepsBothPossiblePointersReadableUntilACompleteRetry() {
        val fixture = Fixture(temp.newFolder("failed-activation"))
        val oldDirectory = fixture.install("old")
        val page = fixture.page()
        val prepared = fixture.stage("write-failed")
        var failedDirectory: File? = null
        try {
            assertThrows(IOException::class.java) {
                fixture.store.publish(prepared) {
                    // SharedPreferences may change its in-memory pointer before commit fails.
                    fixture.active = it
                    failedDirectory = fixture.directory()
                    throw IOException("simulated pointer disk failure")
                }
            }
        } finally { fixture.store.discardStage(prepared) }
        assertTrue(oldDirectory.isDirectory)
        assertTrue(failedDirectory!!.isDirectory)
        assertEquals("reader-old", page.read("lazy/reader.js"))
        assertEquals("reader-write-failed", failedDirectory!!.resolve("lazy/reader.js").readText())

        fixture.install("retry")
        assertFalse(failedDirectory!!.exists())
        assertEquals("reader-old", page.read("lazy/reader.js"))
        assertEquals("reader-retry", fixture.page().read("lazy/reader.js"))
    }

    @Test fun cleanupKeepsPinnedPagesCurrentPublicationAndInProgressStaging() {
        val fixture = Fixture(temp.newFolder("cleanup"))
        val unused = fixture.install("unreferenced")
        val pinnedDirectory = fixture.install("pinned")
        assertFalse(unused.exists())
        val page = fixture.page()
        val stage = fixture.stage("preparing")
        val current = fixture.install("current")

        // Another updater/Activity in the same process must respect every existing handler.
        WebAssetStore(fixture.root).prune(fixture::directory)
        assertTrue(stage.isDirectory)
        assertTrue(pinnedDirectory.isDirectory)
        assertTrue(current.isDirectory)
        assertEquals("reader-pinned", page.read("lazy/reader.js"))
        fixture.store.discardStage(stage)
        assertFalse(stage.exists())
    }

    @Test fun pinnedResolverRejectsTraversalAndMissingPaths() {
        val fixture = Fixture(temp.newFolder("paths"))
        fixture.install("safe")
        temp.root.resolve("outside.txt").writeText("outside")
        val page = fixture.page()
        assertNull(page.file("../../outside.txt"))
        assertNull(page.file(""))
        assertNull(page.file("missing.js"))
        assertEquals("reader-safe", page.read("/lazy/reader.js"))
    }
    @Test fun documentedResourceTransitionsUseActualPointerAndLazyReadEvidence() {
        val fixture = Fixture(temp.newFolder("state-machine"))
        val previous = fixture.install("before")
        val page = fixture.page()
        val transitions = org.json.JSONArray()
        fun observed(event: String, state: String, evidence: String) {
            transitions.put(org.json.JSONObject().put("event", event).put("state", state).put("evidence", evidence))
        }

        val incomplete = fixture.stage("broken", index = false)
        assertTrue(incomplete.isDirectory)
        observed("A01", "Preparing", "Prepared candidate directory exists; active pointer remains " + fixture.active)
        try {
            assertThrows(IllegalStateException::class.java) {
                fixture.store.publish(incomplete) { fixture.active = it }
            }
        } finally { fixture.store.discardStage(incomplete) }
        assertEquals(previous, fixture.directory())
        assertEquals("reader-before", page.read("lazy/reader.js"))
        observed("A02", "Current", "Rejected missing index; previous pointer and lazy bytes remain readable")

        val prepared = fixture.stage("after")
        observed("A01", "Preparing", "Complete retry directory exists with index and lazy resource")
        val next = try { fixture.store.publish(prepared) { fixture.active = it } }
            finally { fixture.store.discardStage(prepared) }
        assertEquals(next, fixture.directory())
        assertNotEquals(previous, next)
        observed("A03", "Published", "Active pointer names a new complete directory: " + next.name)
        assertEquals("reader-before", page.read("lazy/reader.js"))
        assertTrue(previous.isDirectory)
        observed("A04", "Published", "Existing page reads reader-before after new publication")
        val newPage = fixture.page()
        assertEquals("reader-after", newPage.read("lazy/reader.js"))
        observed("A05", "Current", "New page reads reader-after from the new directory")

        System.getenv("REDUCTION_UPDATE_EVIDENCE_DIR")?.takeIf { it.isNotBlank() }?.let { location ->
            File(location).apply { mkdirs() }.resolve("assets.json").writeText(
                org.json.JSONObject().put("schema", 1).put("producer", "WebAssetStoreTest")
                    .put("testTask", System.getProperty("reduction.updateEvidenceTask", "unbound"))
                    .put("status", "passed")
                    .put("scope", "Production resource store and handler resolver; local filesystem byte reads")
                    .put("transitions", transitions).toString(2)
            )
        }
    }

}
