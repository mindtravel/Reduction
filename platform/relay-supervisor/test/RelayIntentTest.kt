package com.mindtravel.reduction.platform.relaysupervisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class RelayIntentTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val ownerFixture = """
        {
            "schema":  1,
            "identity":  "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            "desired":  "Running",
            "runtime":  "C:\\Users\\Test\\AppData\\Local\\Reduction\\installation.json"
        }
    """.trimIndent()

    @Test
    fun `RL01 start from Stopped becomes Running`() {
        val stopped = RelayIntent(desired = RelayIntent.Desired.Stopped)
        val result = stopped.apply(Operation.Start)
        assertTrue(result is IntentResult.Applied)
        val intent = (result as IntentResult.Applied).intent
        assertEquals(RelayIntent.Desired.Running, intent.desired)
        assertTrue(intent.isRunning)
    }

    @Test
    fun `RL04 start when already Running yields no new actions`() {
        val running = RelayIntent(desired = RelayIntent.Desired.Running)
        val result = running.apply(Operation.Start)
        assertTrue(result is IntentResult.Applied)
        assertEquals(running, (result as IntentResult.Applied).intent)

        val actions = decide(running, Observed(ChildObservation.Running(1)), nowMillis = 10, settings = RelaySettings())
        assertFalse(actions.any { it == Action.StartTunnel })
    }

    @Test
    fun `RL05 stop becomes Stopped`() {
        val running = RelayIntent(desired = RelayIntent.Desired.Running)
        val result = running.apply(Operation.Stop)
        assertEquals(RelayIntent.Desired.Stopped, (result as IntentResult.Applied).intent.desired)
    }

    @Test
    fun `Runtime rewrites only the runtime path`() {
        val intent = RelayIntent(
            desired = RelayIntent.Desired.Running,
            runtime = "C:\\old\\installation.json",
        )
        val result = (intent.apply(Operation.Runtime("C:\\new\\installation.json")) as IntentResult.Applied).intent
        assertEquals("C:\\new\\installation.json", result.runtime)
        assertEquals(intent.desired, result.desired)
        assertEquals(intent.identity, result.identity)
    }

    @Test
    fun `owner json round trips a fixture produced by Write-RelayOwner`() {
        val file = temporary.newFile("owner.json").toPath()
        Files.writeString(file, ownerFixture, StandardCharsets.UTF_8)

        val intent = RelayIntent.parse(file)
        assertEquals(1, intent.schema)
        assertEquals("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", intent.identity)
        assertEquals(RelayIntent.Desired.Running, intent.desired)
        assertEquals("C:\\Users\\Test\\AppData\\Local\\Reduction\\installation.json", intent.runtime)

        assertEquals(ownerFixture, intent.toJson())
        assertEquals(intent, RelayIntent.parse(intent.toJson()))
    }

    @Test
    fun `absent owner file means Stopped`() {
        val missing = temporary.root.toPath().resolve("does-not-exist.json")
        val intent = RelayIntent.parse(missing)
        assertEquals(RelayIntent.Desired.Stopped, intent.desired)
        assertFalse(intent.isRunning)
    }
}
