package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WorkspaceReadDeclarationTest {
    @Test fun theSameDeclarationIsUsedBeforeCheckingTheBoundPdfSource() {
        val disabled = WorkspaceReadTool({ _, _ -> error("Unexpected workspace read") })
        val enabled = WorkspaceReadTool(
            { _, _ -> error("Unexpected workspace read") },
            paper = { error("The declaration cannot open an arXiv document") },
            attachment = { _, _ -> error("The declaration cannot open a card") },
            defaultReference = "different/context",
        )
        assertEquals(WorkspaceReadTool.specification, disabled.spec)
        assertEquals(disabled.spec.toJson().toString(), enabled.spec.toJson().toString())
        for (source in listOf("card", "id", "ref")) {
            val arguments = JSONObject().put(source, "private").put("page", 1)
            val failure = assertThrows(ToolProblem::class.java) { disabled.execute(arguments.toString()) }
            assertEquals("permission", failure.code)
        }
    }
}
