package com.mindtravel.reduction.feature.chat.model.tools

import com.mindtravel.reduction.legacy.core.tools.ActivityTarget
import com.mindtravel.reduction.legacy.core.tools.AgentActivity
import com.mindtravel.reduction.legacy.core.tools.AgentRuns
import com.mindtravel.reduction.legacy.core.tools.AgentWorkflow

import com.mindtravel.reduction.model.chat.ChatImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AcceptanceQueueTest {
    @Test fun workflowRejectsCoercedNodesAndDependencies() {
        val workflow = AgentWorkflow()
        assertFalse(workflow.define("p", "plan", """[{"id":1,"task":"work"}]""").ok)
        assertFalse(workflow.define("p", "plan", """[{"id":"a","task":"work","deps":"b"}]""").ok)
        assertFalse(workflow.define("p", "plan", """[{"id":"a","task":"work","deps":[1]}]""").ok)
        assertTrue(workflow.define("p", "plan", """[{"id":"a","task":"work","deps":[]}]""").ok)
    }

    @Test fun readOnlySupplementCarriesOnlyVerifiedEvidenceIntoClosure() {
        val file = File(temporary.root, "review-evidence.json")
        val runs = testAgentRuns(file)
        val original = runs.add("old", "project", "/project", "deliver report")
        runs.end(original, AgentRuns.FAILED)
        val proof = runs.add("proof", "project", "/project", "correct report", taskOf = original.number)
        proof.evidenceRefs = mapOf("reply/proof" to "corrected text")
        runs.end(proof, AgentRuns.REVIEW)
        val reviewer = runs.add("review", "project", "/project", "verify correction", reviewOf = proof.number)
        reviewer.reviewVerdict = "PASS"
        reviewer.evidenceRefs = mapOf("tool/check" to "original inspected")
        runs.end(reviewer, AgentRuns.REVIEW)
        val row = org.json.JSONObject().put("item", 1).put("verdict", "PASS").put("reason", "checked")
            .put("ref", "reply/proof").put("reviewer", reviewer.number).put("verifyRef", "tool/missing")
        fun evidence() = org.json.JSONArray().put(row).toString()
        assertFalse(runs.accept(proof.number, evidence()))
        row.put("verifyRef", "tool/check")
        row.put("item", "1")
        assertFalse(runs.accept(proof.number, evidence()))
        row.put("item", 1).put("reviewer", reviewer.number.toString())
        assertFalse(runs.accept(proof.number, evidence()))
        assertEquals(AgentRuns.REVIEW, proof.outcome)
        row.put("reviewer", reviewer.number)
        assertTrue(runs.accept(proof.number, evidence()))
        val restored = testAgentRuns(file)
        row.put("ref", "review/${reviewer.number}/tool/check")
        restored.resolveFailure(original.number, proof.number, evidence())
        assertEquals(proof.number, restored.find(original.number)?.resolvedBy)
    }

    @Test fun previouslyAcceptedSupplementCanUseItsLinkedReviewWithoutReacceptance() {
        val ledger = testAgentRuns()
        val original = ledger.add("failed", "p", "/p", "report")
        ledger.end(original, AgentRuns.FAILED)
        val proof = ledger.add("supplement", "p", "/p", "result", taskOf = original.number)
        ledger.end(proof, AgentRuns.DONE)
        val review = ledger.add("verify", "p", "/p", "inspect", reviewOf = proof.number)
        review.evidenceRefs = mapOf("tool/data" to "measured")
        ledger.end(review, AgentRuns.REVIEW)
        val ref = "review/${review.number}/tool/data"
        val evidence = """[{"item":1,"ref":"$ref","verdict":"PASS","reason":"verified"}]"""
        review.reviewVerdict = "FAIL"
        ledger.resolveFailure(original.number, proof.number, evidence)
        assertEquals(0, original.resolvedBy)
        assertFalse(proof.evidenceRefs.containsKey(ref))
        review.reviewVerdict = "PASS"
        ledger.resolveFailure(original.number, proof.number, evidence)
        assertEquals(proof.number, original.resolvedBy)
        assertEquals("measured", proof.evidenceRefs[ref])
    }
    @get:Rule val temporary = TemporaryFolder()

    @Test fun persistedAttemptsRequireACurrentPhaseAndArchivedAttemptsMustBeTerminal() {
        val file = File(temporary.root, "dispatch-format.sqlite3")
        val ledger = testAgentRuns(file)
        val run = ledger.add("fixture", "project", "/project", "read")
        val snapshot = ledger.exportSnapshot()
        val row = snapshot.getJSONArray("runs").getJSONObject(0)
        row.remove("phase")
        seedAgentLedger(file, snapshot)
        assertTrue(runCatching { testAgentRuns(file) }.exceptionOrNull()?.message.orEmpty().contains("独立转换"))
        row.put("phase", "archived")
        seedAgentLedger(file, snapshot)
        assertTrue(runCatching { testAgentRuns(file) }.exceptionOrNull()?.message.orEmpty().contains("已结束状态"))
        row.put("outcome", AgentRuns.REVIEW)
        seedAgentLedger(file, snapshot)
        val restored = testAgentRuns(file)
        assertTrue(restored.unfinished().isEmpty())
        assertEquals(AgentRuns.REVIEW, restored.find(run.number)?.outcome)
    }

    @Test fun allOpenOriginalsRemainVisibleAfterDeliveryAndReload() {
        val file = File(temporary.root, "runs.json")
        val runs = testAgentRuns(file)
        val originals = (1..9).map {
            val run = runs.add("w$it", "project", "/project", "write $it", write = true)
            runs.end(run, AgentRuns.REVIEW)
            run.number
        }
        val review = runs.add("review", "project", "/project", "verify", reviewOf = originals.first())
        review.reviewVerdict = "PASS"
        review.evidenceRefs = mapOf("tool/check" to "verified")
        runs.end(review, AgentRuns.REVIEW)
        runs.add("pending", "project", "/project", "verify", reviewOf = originals.last())
        val workflow = AgentWorkflow()
        check(workflow.define("p", "plan", """[{"id":"n","task":"write"}]""").ok)
        check(workflow.start("p", "n", originals[1]).ok)
        val saved = runs.exportSnapshot()
        saved.getJSONArray("runs").getJSONObject(2).put("needsUserCheck", true)
        seedAgentLedger(file, saved)
        val restored = testAgentRuns(file)
        check(restored.find(originals[2])!!.needsUserCheck)
        val queued = restored.reviewQueue()
        val queuedByNumber = (0 until queued.length()).map(queued::getJSONObject).associateBy { it.getInt("run") }
        assertEquals(originals.toSet(), queuedByNumber.keys)
        assertEquals(listOf(originals.first(), review.number),
            queuedByNumber.getValue(originals.first()).getJSONArray("pending").let { ids -> (0 until ids.length()).map(ids::getInt) })
        check(queuedByNumber.getValue(originals[2]).getBoolean("needsUserCheck"))
        val rows = org.json.JSONObject(AgentActivity.json(restored.all(), workflow, Int.MAX_VALUE)).getJSONArray("runs")
        val byNumber = (0 until rows.length()).map(rows::getJSONObject).associateBy { it.getInt("number") }
        assertEquals(originals.toSet(), byNumber.keys)
        check(byNumber.getValue(originals[1]).getBoolean("bound"))
        originals.forEach { number ->
            val detail = org.json.JSONObject(AgentActivity.detail(restored, workflow, ActivityTarget.Task(number)))
            check(detail.getString("task").startsWith("write"))
        }
        val original = byNumber.getValue(originals.first())
        assertEquals("PASS", original.getString("reviewVerdict"))
        assertEquals("tool/check", original.getJSONArray("reviewEvidence").getString(0))
    }

    @Test fun failedOriginalSurvivesHistoryPressure() {
        val file = File(temporary.root, "agent-runs.json")
        val runs = testAgentRuns(file)
        val original = runs.add("first", "project", "/project", "write", write = true)
        runs.end(original, AgentRuns.FAILED)
        val proof = runs.add("proof", "project", "/project", "read")
        proof.evidenceRefs = mapOf("tool/read" to "verified")
        runs.end(proof, AgentRuns.DONE, "checked")
        val delivery = runs.add("delivery", "project", "/project", "read")
        val images = listOf(ChatImage("proof.png", "image/png", "QUJD"))
        runs.end(delivery, AgentRuns.DONE, report = "annotated delivery", images = images)
        repeat(40) {
            val other = runs.add("read-$it", "project", "/project", "read")
            runs.end(other, AgentRuns.DONE, "plain report")
        }
        val snapshot = runs.exportSnapshot()
        val attempts = snapshot.getJSONArray("runs")
        repeat(attempts.length()) { attempts.getJSONObject(it).put("phase", "archived") }
        seedAgentLedger(file, snapshot)
        val restored = testAgentRuns(file)
        restored.add("current", "project", "/project", "start current execution")
        assertEquals(AgentRuns.FAILED, restored.find(original.number)?.outcome)
        assertEquals(proof.evidenceRefs, restored.find(proof.number)?.evidenceRefs)
        assertEquals("annotated delivery", restored.find(delivery.number)?.deliveryReport)
        assertEquals(images, restored.find(delivery.number)?.deliveryImages)
        assertEquals(30, restored.all().size)
        assertFalse(restored.all().any { it.launcherId == "read-0" })
    }
}
