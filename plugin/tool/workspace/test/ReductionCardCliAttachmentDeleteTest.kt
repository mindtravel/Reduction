package com.mindtravel.reduction.plugin.tool.workspace.cards

import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ReductionCardCliAttachmentDeleteTest {
    @Test
    fun attachmentDeleteUsesTheSameCardOperationAsTheCardTool() {
        var request: JSONObject? = null
        var reads = 0
        val cli = ReductionCardCli { arguments, _ ->
            if (arguments.optJSONObject("do")?.optBoolean("source") == true) {
                reads++
                ToolExecution("""{"id":"card-1","name":"卡片016","revision":"r","lifecycleRevision":"life"}""")
            } else {
                request = arguments
                ToolExecution("""{"status":"deleted"}""")
            }
        }

        cli.execute(JSONObject().put("argv", JSONArray(listOf("card", "attachment", "delete", "卡片016", "abc123"))), null)

        val operation = requireNotNull(request).getJSONObject("do")
        // The delete addresses the card by the stable id it just read, not by the name typed.
        assertEquals("card-1", request!!.getString("card"))
        assertEquals("attachment.delete", operation.getString("action"))
        assertEquals("abc123", operation.getString("id"))
        assertEquals("life", operation.getString("revision"))
        assertEquals(1, reads)
    }
}
