package com.mindtravel.reduction.plugin.harness.superagent.core

import org.json.JSONObject

/** The standalone Core uses its in-memory repository; the same fixture is reused by application SQLite tests. */
class SuperAgentCoreConformanceTest : SuperAgentCoreReplayContract() {
    override fun open(initial: JSONObject): ReplaySession = KotlinReplaySession(initial)
}
