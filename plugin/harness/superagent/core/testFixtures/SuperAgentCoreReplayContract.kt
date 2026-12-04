package com.mindtravel.reduction.plugin.harness.superagent.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test

/**
 * Shared test-only contract for the independently compiled pinned Core and application storage adapters.
 *
 * Extend with a concrete test which opens the REAL Kotlin Engine and empty
 * repositories. SuperAgentCoreConformanceTest supplies that adapter; this abstract
 * class alone is deliberately not a passing or failing Kotlin-port test.
 *
 * The adapter receives only initial port configuration, time and arguments,
 * never expected results. Do not copy domain rules or golden results into it
 * or run the TypeScript oracle from it. See the superagent test README.
 */
abstract class SuperAgentCoreReplayContract {
    protected abstract fun open(initial: JSONObject): ReplaySession

    interface ReplaySession : AutoCloseable {
        fun setTime(isoTime: String)

        /**
         * Invoke the real Engine, or setPolicy/pure-query fixture action.
         * Return exactly {"result": value} (void => JSON null) or
         * {"error": {"name": ..., "message": ..., "code": ... if present}}.
         * Unexpected adapter/setup errors must propagate.
         */
        fun invoke(method: String, arguments: JSONArray): JSONObject

        /** Read real repositories, production queries and passive port logs. */
        fun snapshot(): JSONObject
    }

    @Test fun sa001ReceiveIsIdempotent() = replay("SA-001")
    @Test fun sa002RepeatedAcceptKeepsOneTicket() = replay("SA-002")
    @Test fun sa003OneEvalPerThreadBatchesArrivals() = replay("SA-003")
    @Test fun sa004CorrelationOnlyAddsContext() = replay("SA-004")
    @Test fun sa005HumanFollowupBelongsToWorker() = replay("SA-005")
    @Test fun sa006IndependentTicketsCanBothRun() = replay("SA-006")
    @Test fun sa007HumanAnswerReleasesBlockedWork() = replay("SA-007")
    @Test fun sa008ReadyWithoutFollowsCompletes() = replay("SA-008")
    @Test fun sa009ReadyWithFollowsWaitsForSourceClosure() = replay("SA-009")
    @Test fun sa010HumanStoppedWorkDoesNotResume() = replay("SA-010")
    @Test fun sa011ContextDoesNotResumeEndedWork() = replay("SA-011")
    @Test fun sa012RetryRejectsLateOldAssignmentCallbacks() = replay("SA-012")
    @Test fun sa013FailedPreparationRollsBack() = replay("SA-013")
    @Test fun sa014OldEvalCannotDecideAfterPolicyChange() = replay("SA-014")
    @Test fun sa015ChangedPolicyRequeuesOldAssessment() = replay("SA-015")
    @Test fun sa016StageAndRetryFollowUpstreamPriority() = replay("SA-016")
    @Test fun sa017AllOwnersMustHandBackSharedFollowup() = replay("SA-017")
    @Test fun sa018UnreadFollowupReturnsToEval() = replay("SA-018")
    @Test fun sa019ReadAndHandledFollowupStaysHandled() = replay("SA-019")
    @Test fun sa020OwnHumanFollowupResumesUnderSameMandate() = replay("SA-020")

    private fun replay(id: String) {
        val case = corpus.getValue(id)
        // Copies prevent an adapter from mutating subsequent test inputs.
        open(JSONObject(case.getJSONObject("initial").toString())).use { session ->
            val steps = case.getJSONArray("steps")
            for (index in 0 until steps.length()) {
                val step = steps.getJSONObject(index)
                val method = step.getString("method")
                val label = "$id step ${index + 1} $method"
                session.setTime(step.getString("at"))
                val actual = session.invoke(method, JSONArray(step.getJSONArray("args").toString()))
                require(step.has("result") xor step.has("error")) { "$label: malformed oracle outcome" }
                val key = if (step.has("error")) "error" else "result"
                assertJson(label + " outcome", JSONObject().put(key, step.get(key)), actual)
                assertJson(label + " snapshot", step.getJSONObject("expected"), session.snapshot())
            }
        }
    }

    private fun assertJson(label: String, expected: Any?, actual: Any?) {
        val difference = firstDifference(expected, actual, "$")
        if (difference != null) throw AssertionError("$label: $difference")
    }

    /** Compare every field/array entry, reporting one location rather than a huge dump. */
    private fun firstDifference(expected: Any?, actual: Any?, path: String): String? {
        if (expected is JSONObject && actual is JSONObject) {
            for (key in (expected.keys().asSequence().toSet() + actual.keys().asSequence().toSet()).sorted()) {
                val location = "$path/$key"
                if (!expected.has(key)) return "$location: unexpected field"
                if (!actual.has(key)) return "$location: missing field"
                firstDifference(expected.get(key), actual.get(key), location)?.let { return it }
            }
            return null
        }
        if (expected is JSONArray && actual is JSONArray) {
            if (expected.length() != actual.length())
                return "$path: expected ${expected.length()} entries, actual ${actual.length()}"
            for (index in 0 until expected.length())
                firstDifference(expected.get(index), actual.get(index), "$path/$index")?.let { return it }
            return null
        }
        val matches = when {
            expected == null || expected == JSONObject.NULL -> actual == null || actual == JSONObject.NULL
            expected is Number && actual is Number ->
                expected.toString().toBigDecimal().compareTo(actual.toString().toBigDecimal()) == 0
            else -> expected == actual
        }
        return if (matches) null else "$path: expected ${short(expected)}, actual ${short(actual)}"
    }

    private fun short(value: Any?): String = (value?.toString() ?: "null").take(240)

    private companion object {
        const val PIN = "8c32a9dc5d72c033816c6a8110b37f40cf94fba4"
        // From the pinned upstream oracle. A missing step must fail even when all case IDs remain.
        val stepCounts = listOf(2, 8, 9, 2, 7, 8, 7, 5, 7, 7, 8, 13, 3, 7, 4, 24, 15, 7, 10, 7)
        val corpus: Map<String, JSONObject> by lazy {
            val bytes = requireNotNull(SuperAgentCoreReplayContract::class.java
                .getResourceAsStream("/superagent/upstream-conformance.json")) {
                "Missing replay corpus: test setup failure, not Kotlin conformance"
            }.use { it.readBytes() }
            val root = JSONObject(bytes.toString(Charsets.UTF_8))
            require(root.getInt("schemaVersion") == 1)
            require(root.getJSONObject("upstream").getString("commit") == PIN)
            require(root.getString("scope") == "actual-pinned-upstream-core-only")
            val cases = root.getJSONArray("cases")
            val rows = (0 until cases.length()).map { cases.getJSONObject(it) }
            val indexed = rows.associateBy { it.getString("id") }
            require(indexed.size == rows.size) { "Duplicate replay case IDs" }
            val caseIds = stepCounts.indices.map { "SA-" + (it + 1).toString().padStart(3, '0') }
            require(indexed.keys == caseIds.toSet()) {
                "Replay corpus changed: review adapter and all inherited tests"
            }
            for ((id, expected) in caseIds.zip(stepCounts)) {
                val actual = indexed.getValue(id).getJSONArray("steps").length()
                require(actual == expected) { "Replay corpus $id: expected $expected steps, found $actual" }
            }
            indexed
        }
    }
}
