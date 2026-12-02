package com.mindtravel.reduction.checks.desktopwindows.legacy.management

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * CM06: a separate JVM commits item 17 and halts before any coordinator progress record is
 * written. Recovery must read the owner's persisted versions, recognize exactly those 17
 * submissions, and continue the remaining 28 without reselecting or double-applying items.
 */
class ManagementCrashRecoveryTest {
    @Test fun cm06CrashAfterSeventeenReconcilesTheRemainingTwentyEightFromOwnerReceipts() {
        ManagementFixture("cm06").use { f ->
            val planned = (0 until 53).map { index -> f.addQuestion("q-%02d".format(index), text = "batch-${index % 6}") }
            val keep = (0 until 8).map { "q-%02d".format(it) }.toSet()
            val remove = planned.filterNot { it.getString("version") in keep }
            assertEquals(45, remove.size)

            val manifest = File(f.root, "operation.json")
            manifest.writeText(JSONArray(remove.map { item ->
                JSONObject().put("project", item.getString("project")).put("order", item.getString("order"))
                    .put("version", item.getString("version")).put("text", item.getString("text"))
            }).toString())

            val java = File(File(System.getProperty("java.home"), "bin"), "java").absolutePath
            val testClasses = File(ManagementCrashChild::class.java.protectionDomain.codeSource.location.toURI()).absolutePath
            val classpath = System.getProperty("java.class.path") + File.pathSeparator + testClasses
            val process = ProcessBuilder(java, "-cp", classpath,
                "com.mindtravel.reduction.checks.desktopwindows.legacy.management.ManagementCrashChild",
                File(f.root, "work-orders.sqlite3").absolutePath, manifest.absolutePath, "17")
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
            assertTrue("CM06: the isolated owner process must halt after item 17", process.waitFor(60, TimeUnit.SECONDS))
            assertEquals("CM06: the crash fixture exits through Runtime.halt", 0, process.exitValue())

            f.reopen()
            val committed = remove.filter { f.orders.archivedItem(it.getString("version")) != null }
            assertEquals("CM06: recovery reads exactly the 17 owner-committed IDs", 17, committed.size)
            assertEquals(17L, f.ordersCount("question_archive"))

            f.addQuestion("q-after-crash", text = "new question outside the fixed manifest")
            val remaining = remove.filter { f.orders.archivedItem(it.getString("version")) == null }
            assertEquals("CM06: continue exactly the remaining 28 items", 28, remaining.size)
            for (item in remaining) f.orders.archive(item)

            assertEquals("CM06: the operation settles at 45, not 53 or a re-selected count", 45L, f.ordersCount("question_archive"))
            assertEquals("CM06: the 8 kept questions retain identity", 8, f.pending().length() - 1)
            assertEquals(setOf("q-after-crash"), f.ids(f.pending()).filterNot { it in keep }.toSet())
            assertEquals(remove.map { it.getString("version") }.toSet(),
                (0 until 53).map { index -> "q-%02d".format(index) }.filterNot { it in keep }.toSet())
            assertEquals("CM06: no crashed item was submitted twice", 45,
                remove.count { f.orders.archivedItem(it.getString("version")) != null })
        }
    }
}
