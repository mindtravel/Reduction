package com.mindtravel.reduction.runtime.workspace

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceSourcePagesTest {
    @get:Rule val temporary = TemporaryFolder()

    /**
     * A ticket that names no workspace works in its draft, which the desktop keeps under
     * `.local/share/reduction`. That location belongs to the host; only what lies below the
     * workspace root is judged as a copied profile or a private folder.
     */
    @Test fun aDraftUnderTheApplicationDataDirectoryIsAUsableShellRoot() {
        val draft = File(temporary.root.canonicalFile, ".local/share/reduction/native-runtime/work/ticket").apply { mkdirs() }
        File(draft, "notes.txt").writeText("draft")
        File(draft, ".local/share/reduction").mkdirs()
        File(draft, ".ssh").mkdirs()
        val pages = WorkspaceSourcePages(draft, { it }, {})

        val excluded = pages.shellExclusions { true }

        assertEquals(setOf(".local/share/reduction", ".ssh"),
            (0 until excluded.length()).map { excluded.getJSONObject(it).getString("path") }.toSet())
    }
}
