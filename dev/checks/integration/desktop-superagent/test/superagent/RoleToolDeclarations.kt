package com.mindtravel.reduction.checks.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * The orchestrator and a worker are shown the same shell and read tools. The orchestrator's grant is read-only,
 * so its card declaration is the read-only part of the worker's (harness-loop-contract.md, WP01).
 */
internal fun assertRoleToolDeclarations(orchestrator: List<ToolSpec>, worker: List<ToolSpec>) {
    val business = setOf("shell", "read", "card")
    fun specs(all: List<ToolSpec>) = all.filter { it.name in business }.associate { it.name to it.toJson().toString() }
    assertEquals(business, specs(orchestrator).keys)
    assertEquals(specs(orchestrator) - "card", specs(worker) - "card")
    fun cardFields(all: List<ToolSpec>) =
        all.single { it.name == "card" }.parameters.single { it.name == "do" }.fields.map { it.name }.toSet()
    val orchestratorCard = cardFields(orchestrator)
    val workerCard = cardFields(worker)
    assertTrue(workerCard.containsAll(orchestratorCard))
    assertTrue(orchestratorCard.containsAll(setOf("source", "page", "render")))
    assertTrue(orchestratorCard.intersect(setOf("create", "replace", "private", "components")).isEmpty())
    assertTrue(workerCard.containsAll(setOf("create", "replace")))
}
