package com.mindtravel.reduction.platform.relaysupervisor

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RelayRuntimeOperationTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `operation Runtime stores the absolute runtime path and preserves the intent`() {
        val install = temporary.newFolder("runtime").toPath()
        val source = FileIntentSource(install)
        val token = "0123456789abcdef0123456789abcdef"
        source.write(
            RelayIntent(
                desired = RelayIntent.Desired.Running,
                pause = token,
                completedPause = "",
                runtime = "C:\\old\\installation.json",
            ),
        )
        val target = install.resolve("installation.json")

        val exitCode = runMain(
            arrayOf(
                "--install-dir",
                install.toString(),
                "--operation",
                "Runtime",
                "--runtime-path",
                target.toString(),
            ),
        )

        assertEquals(0, exitCode)
        val saved = RelayIntent.parse(source.ownerFile)
        assertEquals(target.toAbsolutePath().normalize().toString(), saved.runtime)
        assertEquals(RelayIntent.Desired.Running, saved.desired)
        assertEquals(token, saved.pause)
    }
}
