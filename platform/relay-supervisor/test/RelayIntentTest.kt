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

    private val token = "0123456789abcdef0123456789abcdef"
    private val otherToken = "fedcba9876543210fedcba9876543210"

    private val ownerFixture = """
        {
            "schema":  1,
            "identity":  "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            "desired":  "Running",
            "pause":  "",
            "completedPause":  "",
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
        assertEquals("", intent.pause)
        assertTrue(intent.isRunning)
    }

    @Test
    fun `RL04 start when already Running yields no new actions`() {
        val running = RelayIntent(desired = RelayIntent.Desired.Running)
        val result = running.apply(Operation.Start)
        assertTrue(result is IntentResult.Applied)
        assertEquals(running, (result as IntentResult.Applied).intent)

        val actions = decide(
            running,
            Observed(
                ChildObservation.Running(1),
                ChildObservation.Running(1),
            ),
            nowMillis = 10,
            settings = RelaySettings(),
        )
        assertFalse(actions.any { it is Action.StartListener || it is Action.StartTunnel })
    }

    @Test
    fun `RL05 stop becomes Stopped`() {
        val running = RelayIntent(desired = RelayIntent.Desired.Running)
        val result = running.apply(Operation.Stop)
        assertEquals(
            RelayIntent.Desired.Stopped,
            (result as IntentResult.Applied).intent.desired,
        )
    }

    @Test
    fun `RL06 pause keeps Running intent and records the token`() {
        val running = RelayIntent(desired = RelayIntent.Desired.Running)
        val result = running.apply(Operation.Pause(token))
        val intent = (result as IntentResult.Applied).intent
        assertEquals(RelayIntent.Desired.Running, intent.desired)
        assertEquals(token, intent.pause)
        assertFalse(intent.isRunning)
    }

    @Test
    fun `RL07 resume same token restores Running`() {
        val paused = RelayIntent(desired = RelayIntent.Desired.Running, pause = token)
        val result = paused.apply(Operation.Resume(token))
        val intent = (result as IntentResult.Applied).intent
        assertEquals(RelayIntent.Desired.Running, intent.desired)
        assertEquals("", intent.pause)
        assertEquals(token, intent.completedPause)
        assertTrue(intent.isRunning)
    }

    @Test
    fun `RL08 stop during pause then resume with original token ends Stopped`() {
        val paused = RelayIntent(desired = RelayIntent.Desired.Running, pause = token)
        val stopped = (paused.apply(Operation.Stop) as IntentResult.Applied).intent
        assertEquals(RelayIntent.Desired.Stopped, stopped.desired)
        assertEquals(token, stopped.pause)

        val resumed = (stopped.apply(Operation.Resume(token)) as IntentResult.Applied).intent
        assertEquals(RelayIntent.Desired.Stopped, resumed.desired)
        assertEquals("", resumed.pause)
        assertEquals(token, resumed.completedPause)
        assertFalse(resumed.isRunning)
    }

    @Test
    fun `Runtime rewrites only the runtime path`() {
        val paused = RelayIntent(
            desired = RelayIntent.Desired.Running,
            pause = token,
            completedPause = otherToken,
            runtime = "C:\\old\\installation.json",
        )
        val result = paused.apply(Operation.Runtime("C:\\new\\installation.json"))
        val intent = (result as IntentResult.Applied).intent
        assertEquals("C:\\new\\installation.json", intent.runtime)
        assertEquals(paused.desired, intent.desired)
        assertEquals(paused.pause, intent.pause)
        assertEquals(paused.completedPause, intent.completedPause)
    }

    @Test
    fun `refusals leave the serialised intent byte-identical`() {
        val paused = RelayIntent(desired = RelayIntent.Desired.Running, pause = token)
        val completed = RelayIntent(
            desired = RelayIntent.Desired.Running,
            completedPause = token,
        )
        val cases = listOf(
            paused to Operation.Start,
            paused to Operation.Pause(otherToken),
            paused to Operation.Resume(otherToken),
            completed to Operation.Resume(otherToken),
            paused to Operation.Resume("not-a-pause-token"),
            paused to Operation.Pause("not-a-pause-token"),
        )
        for ((intent, operation) in cases) {
            val before = intent.toJson()
            val result = intent.apply(operation)
            assertTrue("$operation must be refused", result is IntentResult.Refused)
            assertEquals(before, intent.toJson())
        }
    }

    @Test
    fun `owner json round trips a fixture produced by Write-RelayOwner`() {
        val file = temporary.newFile("owner.json").toPath()
        Files.writeString(file, ownerFixture, StandardCharsets.UTF_8)

        val intent = RelayIntent.parse(file)
        assertEquals(1, intent.schema)
        assertEquals(
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            intent.identity,
        )
        assertEquals(RelayIntent.Desired.Running, intent.desired)
        assertEquals("", intent.pause)
        assertEquals("", intent.completedPause)
        assertEquals(
            "C:\\Users\\Test\\AppData\\Local\\Reduction\\installation.json",
            intent.runtime,
        )

        assertEquals(ownerFixture, intent.toJson())
        val reparsed = RelayIntent.parse(intent.toJson())
        assertEquals(intent, reparsed)
        assertTrue(intent.toJson().contains("\"completedPause\""))
    }

    @Test
    fun `absent owner file means Stopped with no pause`() {
        val missing = temporary.root.toPath().resolve("does-not-exist.json")
        val intent = RelayIntent.parse(missing)
        assertEquals(RelayIntent.Desired.Stopped, intent.desired)
        assertEquals("", intent.pause)
        assertFalse(intent.isRunning)
    }
}
