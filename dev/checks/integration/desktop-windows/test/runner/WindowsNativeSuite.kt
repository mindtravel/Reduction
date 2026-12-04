package com.mindtravel.reduction.checks.desktopwindows.runner

import org.json.JSONArray
import org.json.JSONObject
import org.junit.runner.Description
import org.junit.runner.JUnitCore
import org.junit.runner.Request
import org.junit.runner.manipulation.Filter
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunListener
import java.io.File

/** Run the named native suite, retaining evidence for skips and assumptions as well as assertion failures. */
object WindowsNativeSuite {
    @JvmStatic fun main(args: Array<String>) {
        val manifest = JSONObject(File(args[0]).readText())
        val lane = args[2]
        val suite = manifest.getJSONArray(if (lane == "baseline") "baseline" else "suite")
        val selected = (0 until suite.length()).map(suite::getJSONObject)
            .filter { lane == "baseline" || it.getString("lane") == lane }
        require(selected.isNotEmpty()) { "No cases in selected Windows native lane" }
        val expected = selected.associate { row ->
            val methods = row.getJSONArray("methods")
            row.getString("name") to (0 until methods.length()).map(methods::getString).toSet()
        }
        val events = linkedMapOf<String, JSONObject>()
        fun record(test: Description) = events.getOrPut(test.displayName) {
            JSONObject().put("class", test.className).put("case", test.methodName)
        }

        val junit = JUnitCore()
        junit.addListener(object : RunListener() {
            override fun testStarted(description: Description) { record(description).put("status", "started") }
            override fun testFailure(failure: Failure) {
                record(failure.description).put("status", "failed").put("message", failure.message)
                System.err.println(failure.trace)
            }
            override fun testAssumptionFailure(failure: Failure) {
                record(failure.description).put("status", "assumption").put("message", failure.message)
            }
            override fun testIgnored(description: Description) { record(description).put("status", "ignored") }
            override fun testFinished(description: Description) {
                val row = record(description)
                if (row.optString("status") == "started") row.put("status", "passed")
            }
        })
        val request = Request.classes(*expected.keys.map { Class.forName(it) }.toTypedArray())
        val result = junit.run(if (lane == "baseline") request.filterWith(object : Filter() {
            override fun describe() = "The 45 original Windows native cases"
            override fun shouldRun(description: Description): Boolean = if (description.isTest)
                description.methodName in expected[description.className].orEmpty()
            else description.children.any(::shouldRun)
        }) else request)
        val cases = events.values.groupBy { it.getString("class") }.mapValues { (_, rows) -> rows.map { it.optString("case", "<class initialization>") }.toSet() }
        val passed = result.wasSuccessful() && result.runCount == expected.values.sumOf { it.size } && cases == expected &&
            events.values.all { it.optString("status") == "passed" }
        val report = JSONObject().put("lane", lane).put("passed", passed).put("tests", result.runCount)
            .put("failures", result.failureCount).put("ignored", result.ignoreCount)
            .put("cases", JSONArray(events.values)).put("durationMs", result.runTime)
        File(args[1]).writeText(report.toString(2))
        println("Tests run: "+result.runCount+", Failures: "+result.failureCount+", Ignored: "+result.ignoreCount)
        check(passed) { "Windows native cases did not match the complete suite" }
    }
}
