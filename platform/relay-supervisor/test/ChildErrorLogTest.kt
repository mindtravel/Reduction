package com.mindtravel.reduction.platform.relaysupervisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class ChildErrorLogTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `bounding keeps the tail when the file passes the limit`() {
        val file = temporary.newFile("listener.err.log").toPath()
        val lines = (1..20_000).map { index -> "child log line $index ${"x".repeat(16)}" }
        Files.write(file, lines.joinToString("\n").toByteArray(StandardCharsets.UTF_8))
        assertTrue(Files.size(file) > ChildErrorLog.DEFAULT_MAX_BYTES)

        ChildErrorLog(file).bound()

        assertTrue(Files.size(file) <= ChildErrorLog.DEFAULT_KEEP_BYTES)
        val kept = Files.readString(file, StandardCharsets.UTF_8)
        assertTrue("the last line was dropped", kept.trimEnd().endsWith(lines.last()))
        assertFalse("the oldest line was kept", kept.contains(lines.first()))
        assertTrue(kept.lineSequence().first().startsWith("child log line "))
    }

    @Test
    fun `lastNonEmptyLine ignores blank lines and trims the answer`() {
        val file = temporary.newFile("transport.err.log").toPath()
        Files.writeString(file, "first\n\n  banner exchange: refused  \n\n", StandardCharsets.UTF_8)

        assertEquals(
            "banner exchange: refused",
            ChildErrorLog(file).lastNonEmptyLine(),
        )
    }
}
