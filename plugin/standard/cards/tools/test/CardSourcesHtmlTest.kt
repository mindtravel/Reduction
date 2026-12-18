package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CardSourcesHtmlTest {
    @get:Rule val temp = TemporaryFolder()

    private fun grants(vararg roots: File) = object : WorkspaceDirectoryGrants {
        override val agentDirectories = roots.map { AgentDirectory(it.path, WorkspacePermission.READ) }
    }

    private fun sources(folder: File) = CardSources(temp.newFile("card-sources.json").apply {
        writeText(JSONObject().put("Pages", folder.path).toString())
    })

    @Test
    fun aPageIsDescribedByATicketAndNeverCarriedAsText() {
        val folder = temp.newFolder("pages")
        // Larger than the 1 MB that a text source may be: the body must not ride the bridge.
        val page = File(folder, "report.HTML").apply { writeText("<!doctype html><p>" + "x".repeat(2_000_000)) }
        val sources = sources(folder)

        val raw = sources.read("Pages", "report.HTML", grants(folder))
        val view = JSONObject(raw)

        assertEquals("html", view.getString("format"))
        assertEquals(page.length(), view.getLong("size"))
        assertFalse(view.has("text"))
        assertFalse(view.has("revision"))
        assertTrue(raw.length < 400)
        assertTrue(Regex("[0-9a-f]{32}").matches(view.getString("ticket")))
        assertEquals(page.canonicalFile, sources.html(view.getString("ticket"), grants(folder)))
        assertEquals("html", JSONObject(sources.read("Pages", "report.HTML", grants(folder))).getString("format"))
    }

    @Test
    fun aTicketOpensNothingElseAndStopsWithTheGrant() {
        val folder = temp.newFolder("pages")
        File(folder, "page.htm").writeText("<p>page</p>")
        val sources = sources(folder)
        val ticket = JSONObject(sources.read("Pages", "page.htm", grants(folder))).getString("ticket")

        assertTrue(runCatching { sources.html("0".repeat(32), grants(folder)) }.isFailure)
        assertTrue(runCatching { sources.html("../page.htm", grants(folder)) }.isFailure)
        assertTrue(runCatching { sources.html(ticket, grants()) }.isFailure)
        File(folder, "page.htm").delete()
        assertTrue(runCatching { sources.html(ticket, grants(folder)) }.isFailure)
    }

    @Test
    fun aPageIsNeverWritable() {
        val folder = temp.newFolder("pages")
        val page = File(folder, "page.html").apply { writeText("<p>page</p>") }
        val writable = object : WorkspaceDirectoryGrants {
            override val agentDirectories = listOf(AgentDirectory(folder.path, WorkspacePermission.WRITE))
        }

        assertEquals(CardSources.SaveResult.READ_ONLY, sources(folder).save("Pages", "page.html", "", "changed", writable))
        assertEquals("<p>page</p>", page.readText())
    }
}
