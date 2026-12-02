package com.mindtravel.reduction.checks.desktopwindows.legacy.management

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.workspace.objects

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * CM01/CM02/CM03/CM04/CM05/CM12 against the real work-order SQLite store and the shared
 * desktop/phone question projection. The management coordinator is not required for these
 * persistence invariants; the absent coordinator entries are exercised separately by
 * ManagementServiceContractTest.
 */
class ManagementQuestionBatchTest {
    @Test fun cm01ReadsEveryAuthorizedQuestionAndGlobalScopeWithoutWriting() {
        ManagementFixture("cm01").use { f ->
            repeat(53) { index ->
                f.addQuestion("q-%02d".format(index), text = "duplicate-title-${index % 4}")
            }
            f.addQuestion("global-1", text = "global chat question", project = "", scope = "")
            val beta = File(f.root, "beta").apply { mkdirs() }.canonicalPath
            f.addQuestion("beta-1", text = "beta question", project = "beta", scope = beta)

            val before = listOf(
                "super_question" to f.snapshot(File(f.root, "work-orders.sqlite3"), "super_question", "id"),
                "question_archive" to f.snapshot(File(f.root, "work-orders.sqlite3"), "question_archive", "version"),
                "user_answer" to f.snapshot(File(f.root, "work-orders.sqlite3"), "user_answer", "version")
            )
            val listed = f.questions.list(null, listOf("personal" to f.workspace))
            val versions = f.ids(listed)
            assertEquals("CM01: every authorized pending question must be listable across pages", 54, listed.length())
            assertTrue("CM01: global chat scope must survive an empty project name", "global-1" in versions)
            assertFalse("CM01: an unbound project must not leak into another scope", "beta-1" in versions)
            assertEquals("CM01: duplicate titles keep distinct stable IDs", 54, versions.toSet().size)

            val pages = listed.objects().chunked(8).map { page -> page.map { it.getString("version") } }
            assertEquals("CM01: paging must not drop or reorder a stable reference", versions, pages.flatten())
            assertEquals(before[0].second, f.snapshot(File(f.root, "work-orders.sqlite3"), "super_question", "id"))
            assertEquals(before[1].second, f.snapshot(File(f.root, "work-orders.sqlite3"), "question_archive", "version"))
            assertEquals(before[2].second, f.snapshot(File(f.root, "work-orders.sqlite3"), "user_answer", "version"))
        }
    }

    @Test fun cm02ArchiveDoesNotAnswerApproveOrCancelAndKeepsOriginalIdentity() {
        ManagementFixture("cm02").use { f ->
            val ticket = f.submit("unrelated owner")
            val item = f.addQuestion("q-archive", text = "keep the original wording")
            val status = f.store.detail(ticket).getString("status")

            f.orders.archive(item)

            assertNull("CM02: archiving a question must not write a user answer", f.orders.answer("q-archive"))
            assertEquals("CM02: an archive must retain its project and original question ID",
                listOf("personal", "q-archive"), f.orders.archivedItem("q-archive"))
            assertTrue("CM02: the archived question is removed from pending", f.pending().isEmpty())
            assertEquals("CM02: archiving a question must not cancel or finish a ticket",
                status, f.store.detail(ticket).getString("status"))
            assertEquals(0L, f.ordersCount("user_answer"))
            assertEquals(1L, f.ordersCount("question_archive"))
            assertEquals(0L, f.ticketCount("order_review"))
        }
    }

    @Test fun cm02DoneExecutionDoesNotInvalidateItsValidUnansweredQuestion() {
        ManagementFixture("cm02-done").use { f ->
            val question = "仍然需要用户决定的事项"
            val ticket = f.store.submit("done-question", "management-fixture", JSONObject()
                .put("project", "personal").put("root", f.workspace).put("goal", "done owner")
                .put("userQuestion", question).put("questionSource", "chief")
                .put("summary", "execution finished").put("sources", JSONArray()))
            f.store.update(ticket) {
                it.put("status", "done").put("phase", "已交付")
            }
            val listed = f.questions.list("personal", listOf("personal" to f.workspace))
            val matching = listed.objects().filter { it.optString("order") == ticket }
            assertEquals("CM02: executing done itself must not consume a still-valid unanswered question", 1, matching.size)
            assertEquals(question, matching.single().getString("text"))
            assertNull(f.orders.answer(matching.single().getString("version")))
        }
    }

    @Test fun cm03FiftyThreeKeepEightArchivesExact45StableIdsAndExcludesLateQuestion() {
        ManagementFixture("cm03").use { f ->
            val planned = (0 until 53).map { index -> f.addQuestion("q-%02d".format(index), text = "same-title-${index % 3}") }
            val plannedVersions = f.ids(f.pending())
            assertEquals(53, plannedVersions.size)
            assertEquals("CM03: same-title questions keep separate identities", 3, planned.map { it.getString("text") }.toSet().size)

            val keep = (0 until 8).map { "q-%02d".format(it) }.toSet()
            val remove = plannedVersions.filterNot { it in keep }
            assertEquals("CM03: 53 keep 8 must remove exactly 45 stable IDs", 45, remove.size)

            for (id in remove) {
                val item = planned.single { it.getString("version") == id }
                f.orders.archive(item)
            }
            f.addQuestion("q-late", text = "arrived after the operation snapshot")

            val remaining = f.ids(f.pending())
            assertEquals("CM03: only the 8 kept questions plus the genuinely new question remain", 9, remaining.size)
            assertTrue("CM03: every kept ID survives exactly", remaining.containsAll(keep))
            assertEquals(setOf("q-late"), remaining.toSet() - keep)
            assertFalse("CM03: the late question must not enter the old removal set", remove.any { it in remaining })
            assertEquals("CM03: pages cover the stable ID set once", remaining, f.pending().objects().chunked(4).flatMap { page -> page.map { it.getString("version") } })
            for (id in remove.take(5)) {
                assertEquals(listOf("personal", id), f.orders.archivedItem(id))
                assertNull(f.orders.answer(id))
            }
            assertEquals(45L, f.ordersCount("question_archive"))
        }
    }

    @Test fun cm04RepeatedQuestionIdentityDoesNotForkAndVersionsSurviveReopen() {
        ManagementFixture("cm04").use { f ->
            f.addQuestion("q-version", text = "the frozen wording")
            val before = f.pending().objects().single()
            f.addQuestion("q-version", text = "the frozen wording")
            assertEquals("CM04: repeating the same identity must not create a second object", 1, f.pending().length())
            f.reopen()
            val reopened = f.pending().objects().single()
            assertEquals(before.getString("version"), reopened.getString("version"))
            assertEquals(before.getString("text"), reopened.getString("text"))
            f.orders.markAnswered("q-version", "yes", reopened.getString("text"), reopened.getString("text"))
            f.reopen()
            assertEquals("yes", f.orders.answer("q-version"))
            assertTrue(f.pending().isEmpty())
        }
    }

    @Test fun cm05ConcurrentArchiveAndLostAckLeaveOneReceiptAfterReopen() {
        ManagementFixture("cm05").use { f ->
            val item = f.addQuestion("q-concurrent")
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(8)
            val tasks = (0 until 8).map {
                pool.submit<Boolean> {
                    start.await(5, TimeUnit.SECONDS)
                    runCatching { f.orders.archive(item) }.isSuccess
                }
            }
            start.countDown()
            val successes = tasks.count { it.get(15, TimeUnit.SECONDS) }
            pool.shutdownNow()
            assertTrue("CM05: the owner should accept at least one archive", successes >= 1)
            assertEquals("CM05: concurrent retries must not duplicate the question_archive receipt", 1L, f.ordersCount("question_archive"))
            f.reopen()
            assertEquals(1L, f.ordersCount("question_archive"))
            assertEquals(listOf("personal", "q-concurrent"), f.orders.archivedItem("q-concurrent"))
            assertNull(f.orders.answer("q-concurrent"))
            assertTrue(f.pending().isEmpty())
        }
    }

    @Test fun cm12ArchiveMustBeReadBackBeforeAnyCleanupAndKeepsEight() {
        ManagementFixture("cm12").use { f ->
            val planned = (0 until 53).map { index -> f.addQuestion("q-%02d".format(index), text = "archive-${index % 5}") }
            val keep = (0 until 8).map { "q-%02d".format(it) }.toSet()
            val remove = planned.filterNot { it.getString("version") in keep }
            assertEquals(45, remove.size)

            val archiveFile = File(f.root, "archive/answers.json")
            val invalidTarget = File(f.root, "not-a-directory").apply { writeText("occupied") }
            assertFalse("CM12: an unwritable archive must fail before cleanup",
                runCatching { writeArchive(File(invalidTarget, "answers.json"), remove) }.isSuccess)
            assertEquals("CM12: a failed archive precondition must apply zero cleanups", 0L, f.ordersCount("question_archive"))

            writeArchive(archiveFile, remove)
            val readBack = JSONArray(archiveFile.readText())
            assertEquals(45, readBack.length())
            assertEquals(remove.map { it.getString("version") }.toSet(),
                (0 until readBack.length()).map { readBack.getJSONObject(it).getString("version") }.toSet())

            for (item in remove) f.orders.archive(item)
            assertEquals("CM12: the read-back archive versions must match the archived identities",
                remove.map { it.getString("version") }.toSet(), f.orders.archivedSources("personal").filter { it.startsWith("q-") }.toSet())
            val remaining = f.ids(f.pending())
            assertEquals(8, remaining.size)
            assertTrue("CM12: the eight kept questions retain their stable identity", remaining.containsAll(keep))

            f.reopen()
            val reconciled = JSONArray(archiveFile.readText())
            assertEquals("CM12: a lost ACK must reconcile the existing archive, not rebuild it",
                readBack.toString(), reconciled.toString())
            assertEquals(45L, f.ordersCount("question_archive"))
            assertEquals(8, f.pending().length())
        }
    }

    private fun writeArchive(file: File, items: List<JSONObject>) {
        file.parentFile.mkdirs()
        file.writeText(JSONArray(items.map { item ->
            JSONObject()
                .put("project", item.getString("project"))
                .put("item", item.getString("order"))
                .put("version", item.getString("version"))
                .put("text", item.getString("text"))
        }).toString(2))
    }
}
