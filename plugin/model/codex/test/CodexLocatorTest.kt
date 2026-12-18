package com.mindtravel.reduction.plugin.model.codex

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CodexLocatorTest {
    private fun program(file: File): File {
        file.parentFile.mkdirs()
        file.writeText("#!/bin/sh\n")
        assertTrue(file.setExecutable(true))
        return file.canonicalFile
    }

    @Test fun followsManagedUpdateToNewHashDirectory() {
        val home = Files.createTempDirectory("codex-locator").toFile().canonicalFile
        try {
            val bin = File(home, "OpenAI/Codex/bin")
            val old = program(File(bin, "aaa111/codex.exe"))
            val role = CodexRole("fixture", old.path, null)
            assertEquals(old, role.executable)
            val before = role.programKey
            // Auto-update: the configured directory disappears and a new hash directory appears.
            File(bin, "aaa111").deleteRecursively()
            val updated = program(File(bin, "bbb222/codex.exe"))
            assertEquals(updated, CodexLocator.resolve(old.path))
            assertTrue(role.installed)
            assertEquals(updated, role.executable)
            assertNotEquals(before, role.programKey)
            // The configured path stays an explicit override while it exists.
            program(File(bin, "ccc333/codex.exe"))
            assertEquals(updated, CodexLocator.resolve(updated.path))
        } finally { home.deleteRecursively() }
    }

    @Test fun followsStorePackageUpdateOfSamePublisherOnly() {
        val apps = Files.createTempDirectory("codex-locator").toFile().canonicalFile
        try {
            val old = File(apps, "OpenAI.Codex_26.1.0.0_x64__pub123/app/resources/codex.exe")
            program(File(apps, "OpenAI.Codex_26.2.0.0_x64__other99/app/resources/codex.exe"))
            assertNull(CodexLocator.resolve(old.path))
            val updated = program(File(apps, "OpenAI.Codex_26.2.0.0_x64__pub123/app/resources/codex.exe"))
            assertEquals(updated, CodexLocator.resolve(old.path))
        } finally { apps.deleteRecursively() }
    }

    @Test fun neverSearchesOutsideAManagedLayout() {
        val home = Files.createTempDirectory("codex-locator").toFile().canonicalFile
        try {
            program(File(home, "tools/other/codex.exe"))
            assertNull(CodexLocator.resolve(File(home, "tools/gone/codex.exe").path))
            assertNull(CodexLocator.resolve("relative/codex.exe"))
            assertNull(CodexLocator.resolve(null))
            assertFalse(CodexRole("fixture", File(home, "tools/gone/codex.exe").path, null).installed)
        } finally { home.deleteRecursively() }
    }
}
