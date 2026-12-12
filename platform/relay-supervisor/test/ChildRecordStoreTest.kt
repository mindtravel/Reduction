package com.mindtravel.reduction.platform.relaysupervisor

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.time.Instant
import java.util.concurrent.TimeUnit

class ChildRecordStoreTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString()
    private val classPath = System.getProperty("java.class.path")

    private fun startSleep(): Process = ProcessBuilder(
        java,
        "-cp",
        classPath,
        SleepMain::class.java.name,
        "60_000",
    ).start()

    private fun startInstant(handle: ProcessHandle): Instant {
        awaitUntil("process start instant never became available") {
            handle.info().startInstant().isPresent
        }
        return handle.info().startInstant().get()
    }

    @Test
    fun `children json records the pid and start instant`() {
        val install = temporary.newFolder("records").toPath()
        val store = ChildRecordStore(install)
        val process = startSleep()
        try {
            val handle = process.toHandle()
            val start = startInstant(handle)

            store.record(Child.Listener, handle.pid(), start)

            val root = JSONObject(Files.readString(store.file, StandardCharsets.UTF_8))
            assertEquals(1, root.getInt("schema"))
            val child = root.getJSONArray("children").getJSONObject(0)
            assertEquals(handle.pid(), child.getLong("pid"))
            assertEquals(start.toString(), child.getString("start"))
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `a recorded child with the same start instant is terminated and the file cleared`() {
        val install = temporary.newFolder("stale-same").toPath()
        val store = ChildRecordStore(install)
        val process = startSleep()
        try {
            val handle = process.toHandle()
            store.record(Child.Listener, handle.pid(), startInstant(handle))
            assertTrue(process.isAlive)

            store.terminateStale()

            assertTrue("the recorded child survived", process.waitFor(5, TimeUnit.SECONDS))
            assertFalse(Files.exists(store.file))
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `a reused pid with a different start instant is left alone`() {
        val install = temporary.newFolder("stale-different").toPath()
        val store = ChildRecordStore(install)
        val process = startSleep()
        try {
            val handle = process.toHandle()
            store.record(Child.Listener, handle.pid(), startInstant(handle).plusSeconds(1))

            store.terminateStale()

            assertTrue("a different process generation was killed", process.isAlive)
            assertFalse(Files.exists(store.file))
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }
}
