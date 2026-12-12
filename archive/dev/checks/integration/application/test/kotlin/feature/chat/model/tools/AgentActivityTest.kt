package com.mindtravel.reduction.checks.application.feature.chat.model.tools

import com.mindtravel.reduction.plugin.harness.legacy.core.ActivityTarget
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentActivity
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentWorkflow
import com.mindtravel.reduction.plugin.harness.legacy.core.TaskList

import com.mindtravel.reduction.runtime.api.tasks.DispatchPhase
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AgentActivityTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun taskPanelGroupsRetriesWithoutMergingIndependentTasksOfTheSameName() {
        val runs = testAgentRuns()
        val first = runs.add("same", "p", "/p", "same")
        runs.end(first, AgentRuns.FAILED)
        val retry = runs.add("same", "p", "/p", "same", previous = first)
        runs.end(retry, AgentRuns.DONE)
        val other = runs.add("same", "p", "/p", "same")
        val rows = JSONObject(AgentActivity.json(runs.all())).getJSONArray("runs")
        assertEquals(2, rows.length())
        val original = (0 until rows.length()).map(rows::getJSONObject).single { it.getInt("number") == first.number }
        assertEquals(2, original.getInt("attemptCount"))
        assertEquals(AgentRuns.DONE, original.getString("status"))
    }

    @Test fun longSubmittedReportsStayIndexedInTaskActivity() {
        val runs = testAgentRuns()
        repeat(80) { index ->
            val task = runs.add("Task $index", "p", "/p", "Task $index")
            val report = "Verified delivery $index. ".repeat(80)
            runs.end(task, AgentRuns.DONE, report, submittedReport = report)
        }
        val rows = JSONObject(AgentActivity.json(runs.all(), finishedLimit = Int.MAX_VALUE)).getJSONArray("runs")
        assertEquals((1..80).toSet(), (0 until rows.length()).map { rows.getJSONObject(it).getInt("number") }.toSet())
        val attempt = JSONObject(AgentActivity.detail(runs, AgentWorkflow(), ActivityTarget.Attempt(80)))
        assertTrue(attempt.toString().contains("Verified delivery 79"))
    }

    @Test fun laterResolutionCoversOnlyTheMatchingFailedRetry() {
        val runs = testAgentRuns()
        val original = runs.add("source", "p", "/p", "work", fingerprint = "same")
        runs.end(original, AgentRuns.FAILED)
        val retry = runs.add("retry", "p", "/p", "work", previous = original, fingerprint = "same")
        runs.end(retry, AgentRuns.FAILED)
        val other = runs.add("changed", "p", "/p", "different work", previous = original, fingerprint = "different")
        runs.end(other, AgentRuns.FAILED)
        val proof = runs.add("proof", "p", "/p", "verify", taskOf = original.number)
        runs.end(proof, AgentRuns.DONE)
        original.resolvedBy = proof.number
        val task = TaskList(runs.all(), org.json.JSONArray()).forAttempt(original.number)!!
        assertEquals(listOf(other.number), task.unresolved().map { it.number })
        retry.needsUserCheck = true
        assertEquals(setOf(retry.number, other.number), task.unresolved().map { it.number }.toSet())
        assertEquals(AgentRuns.FAILED, retry.outcome)
    }
    @Test fun acceptedEarlierAttemptCannotSettleTheCurrentWorkflowDelivery() {
        val runs = testAgentRuns()
        val workflow = AgentWorkflow()
        workflow.define("plan", "review", """[{"id":"audit","task":"verify current delivery"}]""")
        val old = runs.add("old", "notes", "/notes", "first", workflowId = "plan", nodeId = "audit")
        runs.end(old, AgentRuns.DONE, "old accepted result")
        val current = runs.add("current", "notes", "/notes", "second", previous = old, workflowId = "plan", nodeId = "audit")
        workflow.start("plan", "audit", current.number)
        runs.end(current, AgentRuns.REVIEW, "new result")
        workflow.finish("plan", "audit", current.number, true, "new result")
        val plan = JSONObject(AgentActivity.json(runs.all(), workflow)).getJSONArray("workflows").getJSONObject(0)
        val node = plan.getJSONArray("nodes").getJSONObject(0)
        assertEquals(AgentWorkflow.REVIEW, node.getString("status"))
        assertEquals(0, plan.getInt("done"))
        assertEquals("${old.number}-1", node.getString("label"))
        assertEquals("new result", JSONObject(AgentActivity.detail(runs, workflow, ActivityTarget.Node("plan", "audit"))).getString("result"))
    }

    @Test fun lateReceiptIsAcceptedOnItsOwnAttemptAndKeepsTheCurrentNodeOnTheRetry() {
        val directory = temporary.newFolder()
        val ledgerFile = File(directory, "runs.json")
        val workflowFile = File(directory, "workflow.json")
        val runs = testAgentRuns(ledgerFile)
        val workflow = AgentWorkflow(workflowFile)
        workflow.define("plan", "review", """[{"id":"audit","task":"verify delivery"}]""")
        val older = runs.add("older", "notes", "/notes", "verify delivery",
            workflowId = "plan", nodeId = "audit", criteria = listOf("Check the receipt"))
        val retry = runs.add("retry", "notes", "/notes", "verify delivery",
            previous = older, workflowId = "plan", nodeId = "audit")
        assertTrue(workflow.start("plan", "audit", retry.number).ok)
        runs.end(retry, AgentRuns.REVIEW, "retry receipt")
        workflow.finish("plan", "audit", retry.number, true, "retry receipt")
        val revision = retry.deliveryRevision

        older.evidenceRefs = mapOf("reply/older" to "late receipt")
        runs.end(older, AgentRuns.REVIEW, "late receipt")

        fun checkReadback(ledger: AgentRuns, plan: AgentWorkflow, olderState: String) {
            val projected = JSONObject(AgentActivity.json(ledger.all(), plan))
                .getJSONArray("workflows").getJSONObject(0).getJSONArray("nodes").getJSONObject(0)
            assertEquals(retry.number, projected.getInt("runNumber"))
            assertEquals("${older.number}-1", projected.getString("label"))
            assertEquals(AgentWorkflow.REVIEW, projected.getString("status"))
            val node = JSONObject(AgentActivity.detail(ledger, plan, ActivityTarget.Node("plan", "audit")))
            val history = node.getJSONArray("history")
            assertEquals(2, history.length())
            for ((index, attempt) in listOf(older, retry).withIndex()) {
                val item = history.getJSONObject(index)
                assertEquals(attempt.number, item.getInt("number"))
                assertEquals("${older.number}-$index", item.getString("label"))
            }
            val detail = JSONObject(AgentActivity.detail(ledger, plan, ActivityTarget.Attempt(older.number)))
            assertTrue(detail.getString("result").startsWith("late receipt"))
            assertEquals(olderState, ledger.find(older.number)?.outcome)
            val unchanged = requireNotNull(ledger.find(retry.number))
            assertEquals(AgentRuns.REVIEW, unchanged.outcome)
            assertEquals("retry receipt", unchanged.result)
            assertEquals(revision, unchanged.deliveryRevision)
            assertEquals("", unchanged.reviewDecision)
        }
        checkReadback(runs, workflow, AgentRuns.REVIEW)
        val evidence = """[{"item":1,"ref":"reply/older","verdict":"PASS","reason":"Synthetic receipt verified"}]"""
        assertTrue(runs.accept(older.number, evidence))
        assertFalse(runs.accept(older.number, evidence))
        checkReadback(testAgentRuns(ledgerFile), AgentWorkflow(workflowFile), AgentRuns.DONE)
    }

    @Test
    fun recentActivityKeepsFailuresBeforeReviewsAndNewCompletions() {
        val runs = testAgentRuns()
        fun add(title: String) = runs.add(title, "project", "/project", title)
        val outcomes = listOf(AgentRuns.FAILED, AgentRuns.LOST, AgentRuns.TIMED_OUT, AgentRuns.REVIEW) +
            List(7) { AgentRuns.DONE }
        val ended = outcomes.mapIndexed { index, outcome ->
            add("task-$index").also { runs.end(it, outcome) }.number.toString()
        }
        val active = add("running").number.toString()
        val tool = AgentActivity.begin("tool", "temporary", false)
        try {
            fun numbers(json: String): List<String> {
                val activity = JSONObject(json)
                assertEquals(2, activity.getInt("total"))
                val rows = activity.getJSONArray("runs")
                return (0 until rows.length()).map { rows.getJSONObject(it).get("number").toString() }
            }
            assertEquals(
                listOf(active, ended[2], ended[1], ended[0], ended[3], ended.last(), "T$tool"),
                numbers(AgentActivity.json(runs.all()))
            )
            assertEquals(
                listOf(active) + ended.reversed() + "T$tool",
                numbers(AgentActivity.json(runs.all(), finishedLimit = Int.MAX_VALUE))
            )
        } finally {
            AgentActivity.end(tool)
        }
    }

    @Test
    fun aWorkflowFailureDoesNotUseAnIndependentHistorySlot() {
        val runs = testAgentRuns()
        val plan = AgentWorkflow()
        val loose = (1..6).map { index ->
            runs.add("attempt-$index", "project", "/project", "history $index").also {
                runs.end(it, AgentRuns.DONE, "done")
            }.number
        }
        val bound = runs.add("bound", "project", "/project", "workflow task")
        check(plan.define("p", "plan", """[{"id":"n","title":"work","task":"work"}]""").ok)
        check(plan.start("p", "n", bound.number).ok)
        runs.end(bound, AgentRuns.FAILED, "failed")

        fun numbers(limit: Int): List<Int> {
            val rows = JSONObject(AgentActivity.json(runs.all(), plan, limit)).getJSONArray("runs")
            return (0 until rows.length()).map { rows.getJSONObject(it).getInt("number") }
        }
        assertEquals(loose.reversed().take(5), numbers(5))
        assertEquals(listOf(bound.number) + loose.reversed(), numbers(Int.MAX_VALUE))
    }

    @Test
    fun replacementAndReviewsAreOneTaskAcrossRestart() {
        val dir = java.nio.file.Files.createTempDirectory("task-list-test").toFile()
        try {
            val file = dir.resolve("runs.json")
            val runs = testAgentRuns(file)
            val original = runs.add("a", "project", "/project", "write the guide", taskTitle = "Guide")
            runs.end(original, AgentRuns.FAILED, "missing example")
            val rejection = runs.add("b", "project", "/project", "inspect", reviewOf = original.number)
            runs.end(rejection, AgentRuns.FAILED, "FAIL")
            val revised = runs.add("c", "project", "/project", "add the example", taskOf = original.number)
            fun row() = JSONObject(AgentActivity.json(runs.all())).getJSONArray("runs").also {
                assertEquals(1, it.length())
            }.getJSONObject(0)
            assertEquals("进行中", row().getString("status"))
            runs.end(revised, AgentRuns.REVIEW, "revision")
            val review = runs.add("d", "project", "/project", "inspect again", reviewOf = revised.number)
            runs.end(review, AgentRuns.REVIEW, "PASS")
            assertEquals(AgentRuns.REVIEW, row().getString("status"))
            revised.evidenceRefs = mapOf("reply/guide" to "example added")
            assertTrue(runs.accept(revised.number, """[{"item":1,"ref":"reply/guide","verdict":"PASS","reason":"example verified"}]"""))
            val restored = testAgentRuns(file)
            val summary = JSONObject(AgentActivity.json(restored.all())).getJSONArray("runs")
            assertEquals(1, summary.length())
            assertEquals("Guide", summary.getJSONObject(0).getString("title"))
            assertEquals(AgentRuns.DONE, summary.getJSONObject(0).getString("status"))
            assertEquals(original.number, summary.getJSONObject(0).getInt("number"))
            val detail = JSONObject(AgentActivity.detail(restored, AgentWorkflow(), ActivityTarget.Task(original.number)))
            assertEquals(4, detail.getJSONArray("history").length())
            assertEquals("missing example", JSONObject(AgentActivity.detail(restored, AgentWorkflow(), ActivityTarget.Attempt(original.number))).getString("result"))
            assertEquals(AgentRuns.FAILED, restored.find(original.number)!!.outcome)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun retriesShareAHeadlineButUnrelatedTasksOfTheSameNameDoNot() {
        val runs = testAgentRuns()
        val first = runs.add("a", "p", "/p", "check")
        runs.end(first, AgentRuns.FAILED)
        val retry = runs.add("b", "p", "/p", "check", previous = first)
        runs.end(retry, AgentRuns.REVIEW)
        val verdict = runs.add("c", "p", "/p", "review", reviewOf = retry.number)
        runs.end(verdict, AgentRuns.FAILED)
        verdict.reviewVerdict = "FAIL"
        val unrelated = runs.add("d", "p", "/p", "check")
        runs.end(unrelated, AgentRuns.DONE)
        val all = JSONObject(AgentActivity.json(runs.all())).getJSONArray("runs")
        assertEquals(2, all.length())
        assertEquals(first.number, all.getJSONObject(0).getInt("number"))
        assertEquals(AgentRuns.FAILED, all.getJSONObject(0).getString("status"))
        assertEquals(unrelated.number, all.getJSONObject(1).getInt("number"))
    }

    @Test
    fun oldWorkflowAndItsReviewedRunsAppearUnderTheCurrentNode() {
        fun plan(id: String, number: Int, next: String = "") = JSONObject()
            .put("id", id).put("displayPlan", next)
            .put("nodes", org.json.JSONArray().put(JSONObject().put("id", "n").put("runNumber", number)))
        val r = testAgentRuns()
        val old = r.add("first", "p", "/p", "first brief", workflowId = "old", nodeId = "n")
        r.end(old, AgentRuns.FAILED)
        val review = r.add("check", "p", "/p", "check", reviewOf = old.number)
        r.end(review, AgentRuns.FAILED)
        val done = r.add("finish", "p", "/p", "new brief", workflowId = "new", nodeId = "n")
        r.end(done, AgentRuns.DONE)
        val list = TaskList(r.all(), org.json.JSONArray().put(plan("old", old.number, "new")).put(plan("new", done.number)))
        assertEquals(1, list.plans.length())
        assertEquals(1, list.rows().size)
        assertEquals(3, list.forNode("new", "n")!!.historySize)
        assertEquals(AgentRuns.DONE, list.forNode("new", "n")!!.status)
    }

    @Test
    fun aHostDeliveryCountsOnlyWithItsAcceptedReceipt() {
        val old = AgentRuns.Run(1, "one", "p", "/p", "deliver", true, true, 0, outcome = AgentRuns.FAILED, resolvedBy = 2,
            phase = DispatchPhase.Archived)
        val receipt = AgentRuns.Run(2, "two", "p", "/p", "verify", false, false, 0, outcome = AgentRuns.REVIEW,
            phase = DispatchPhase.Archived)
        fun projection() = TaskList(listOf(receipt, old), org.json.JSONArray()).forAttempt(1)!!
        assertEquals(AgentRuns.FAILED, projection().status)
        receipt.outcome = AgentRuns.DONE
        assertEquals(AgentRuns.DONE, projection().status)
        assertEquals(2, projection().historySize)
        assertEquals(AgentRuns.FAILED, old.outcome)
    }

    @Test
    fun anySuccessfulExecutionKeepsTheTaskDoneEvenAfterAnotherFailure() {
        val runs = testAgentRuns()
        val first = runs.add("1", "p", "/p", "deliver")
        runs.end(first, AgentRuns.FAILED, "first error")
        val winner = runs.add("2", "p", "/p", "revise", taskOf = first.number)
        runs.end(winner, AgentRuns.DONE, "accepted result")
        val later = runs.add("3", "p", "/p", "try again", previous = winner)
        fun checkSummary() {
            val summary = JSONObject(AgentActivity.json(runs.all()))
            assertEquals(0, summary.getInt("total"))
            val rows = summary.getJSONArray("runs")
            assertEquals(1, rows.length())
            assertEquals(AgentRuns.DONE, rows.getJSONObject(0).getString("status"))
            assertEquals("accepted result", rows.getJSONObject(0).getString("result"))
        }
        checkSummary()
        runs.end(later, AgentRuns.FAILED, "later error")
        val review = runs.add("4", "p", "/p", "check", reviewOf = later.number)
        runs.end(review, AgentRuns.FAILED)
        checkSummary()
        val history = JSONObject(AgentActivity.detail(runs, AgentWorkflow(), ActivityTarget.Task(first.number))).getJSONArray("history")
        assertEquals(4, history.length())
        assertEquals("later error", history.getJSONObject(2).getString("result"))
    }

    private fun run(
        task: String,
        write: Boolean = false,
        changesProject: Boolean = false
    ): AgentRuns.Run = testAgentRuns().add(
        "t1", "notes", "/a/notes", task, write = write, changesProject = changesProject
    )

    @Test
    fun aRunIsNamedByWhatItMayDo() {
        assertEquals("改代码", AgentActivity.kind(run("修界面", write = true, changesProject = true)))
        assertEquals("改代码", AgentActivity.kind(run("导出资料", write = true)))
        assertEquals("验收", AgentActivity.kind(run("验收：检查改动\n附任务卡")))
        assertEquals("只读分析", AgentActivity.kind(run("查资料\n验收标准：给出链接")))
    }

    @Test
    fun ledgerListsOldRunsAndReadsOnlyRequestedReceiptInFull() {
        val runs = testAgentRuns()
        val workflow = AgentWorkflow()
        val original = "第一段。".repeat(400) + "最终读回。"
        repeat(6) { index ->
            val run = runs.add("attempt-$index", "project", "/project", "任务 $index")
            runs.end(run, AgentRuns.REVIEW, original)
        }
        val compact = JSONObject(AgentActivity.json(runs.all(), workflow)).getJSONArray("runs")
        val ledger = JSONObject(AgentActivity.json(runs.all(), workflow, Int.MAX_VALUE)).getJSONArray("runs")
        assertEquals(5,compact.length())
        assertEquals(6,ledger.length())
        assertEquals(true,ledger.getJSONObject(5).getString("result").endsWith("…"))
        assertEquals(original,JSONObject(AgentActivity.detail(runs, workflow, ActivityTarget.Task(1))).getString("result"))
        assertEquals("{}",AgentActivity.detail(runs, workflow, ActivityTarget.Task(999)))
    }

    @Test
    fun theActivityCountsKindsAndTheWhole() {
        val runs = testAgentRuns()
        runs.add("t1", "project", "/a/project", "修界面", write = true, changesProject = true)
        runs.add("t2", "notes", "/a/notes", "验收：检查改动")
        runs.add("t3", "notes", "/a/notes", "查资料")
        runs.end(runs.add("t4", "notes", "/a/notes", "再查资料"), AgentRuns.DONE, "做完了")

        val json = JSONObject(AgentActivity.json(runs.unfinished()))
        val details = json.getJSONArray("runs")
        assertEquals(3, details.length())
        val first = details.getJSONObject(0)
        assertEquals(1, first.getInt("number"))
        assertEquals("修界面", first.getString("title"))
        assertEquals("改代码", first.getString("kind"))
        assertEquals(true, first.getBoolean("write"))
        assertEquals(runs.unfinished().first().startedAt, first.getLong("startedAt"))
        assertEquals(3, json.getInt("total"))
        assertEquals(3, json.getJSONArray("kinds").length())
        assertEquals("改代码", json.getJSONArray("kinds").getJSONObject(0).getString("kind"))
        assertEquals("验收", json.getJSONArray("kinds").getJSONObject(1).getString("kind"))
        assertEquals("只读分析", json.getJSONArray("kinds").getJSONObject(2).getString("kind"))
    }
}
