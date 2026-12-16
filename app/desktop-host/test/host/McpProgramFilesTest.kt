package com.mindtravel.reduction.app.desktophost.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class McpProgramFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    private val bundle = linkedMapOf(
        "mcp.mjs" to "if (process.argv.includes('--session')) session()\n",
        "media.mjs" to "export const media = 2\n",
        "adapters/cua.mjs" to "export const adapter = 2\n",
        "package.json" to "{\"name\":\"mcp\"}\n",
        "package-lock.json" to "{\"lockfileVersion\":3}\n",
    )

    private fun refresh(home: File, files: Map<String, String> = bundle) =
        McpProgramFiles.refresh(home, files.keys.toList()) { name -> files[name]?.byteInputStream() }

    private fun installed(home: File, files: Map<String, String>) =
        files.forEach { (name, text) -> File(home, name).apply { parentFile.mkdirs(); writeText(text) } }

    /** The 2026-12-16 failure: the host started `mcp.mjs --session` against a helper that predates it. */
    @Test fun anOlderInstalledHelperIsBroughtUpToTheBundledProgram() {
        val home = temporary.newFolder()
        installed(home, bundle + mapOf("mcp.mjs" to "one request per process\n", "media.mjs" to "export const media = 1\n"))
        File(home, "adapters/cua.mjs").delete()
        File(home, "node_modules/kept/package.json").apply { parentFile.mkdirs(); writeText("{}") }
        File(home, "tool-catalog.json").writeText("user state")

        assertEquals(McpProgramFiles.State.UPDATED, refresh(home))

        bundle.forEach { (name, text) -> assertEquals(name, text, File(home, name).readText()) }
        assertTrue(File(home, "mcp.mjs").readText().contains("--session"))
        assertEquals("{}", File(home, "node_modules/kept/package.json").readText())
        assertEquals("user state", File(home, "tool-catalog.json").readText())
        assertFalse(home.walkTopDown().any { it.name.endsWith(".update") })
        assertEquals(McpProgramFiles.State.CURRENT, refresh(home))
    }

    @Test fun nothingIsWrittenBeforeAnyPluginWasInstalled() {
        val home = temporary.newFolder()
        assertEquals(McpProgramFiles.State.ABSENT, refresh(home))
        assertEquals(0, home.listFiles().orEmpty().size)
    }

    /** A folder that only looks like an installation (no dependency lock) is not ours to rewrite. */
    @Test fun aFolderWithoutTheDependencyLockIsLeftAlone() {
        val home = temporary.newFolder()
        File(home, "mcp.mjs").writeText("someone else's file\n")
        assertEquals(McpProgramFiles.State.ABSENT, refresh(home))
        assertEquals("someone else's file\n", File(home, "mcp.mjs").readText())
    }

    /** New dependencies need the ordinary install; a half-updated program must never be left behind. */
    @Test fun changedDependenciesLeaveTheInstallationUntouchedAndAskForInstall() {
        val home = temporary.newFolder()
        val old = bundle + mapOf("mcp.mjs" to "old helper\n", "package-lock.json" to "{\"lockfileVersion\":2}\n")
        installed(home, old)

        assertEquals(McpProgramFiles.State.NEEDS_INSTALL, refresh(home))

        old.forEach { (name, text) -> assertEquals(name, text, File(home, name).readText()) }
    }
}
