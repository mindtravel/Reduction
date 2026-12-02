package com.mindtravel.reduction.plugin.standard.agentcompany

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceRef
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WorkspaceResultRoutingTest {
    @Test fun switchingCurrentHarnessDoesNotMoveAnExistingResult() {
        val workspace = WorkspaceRef("lab", "machine")
        val reference = WorkspaceResultRef("superagent", workspace, "ticket/record/result")
        var current = "superagent"
        val called = mutableListOf<String>()
        val routing = WorkspaceResultRouting(
            search = { selected, query -> "$current/${selected.id}/$query".also(called::add) },
            readers = mapOf(
                "superagent" to { saved -> "superagent/${saved.resource}".also(called::add) },
                "other" to { error("The current harness does not own this reference") }
            )
        )
        current = "other"
        assertEquals("other/lab/keyword", routing.read(workspace, "keyword", null))
        assertEquals("superagent/ticket/record/result", routing.read(workspace, null, reference))
        assertThrows(IllegalArgumentException::class.java) { routing.read(workspace, null, reference.copy(harnessId = "removed")) }
        assertThrows(IllegalArgumentException::class.java) { routing.read(WorkspaceRef("lab", "another-machine"), null, reference) }
        assertEquals(listOf("other/lab/keyword", "superagent/ticket/record/result"), called)
    }
}
